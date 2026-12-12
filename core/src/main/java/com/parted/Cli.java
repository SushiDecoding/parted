package com.parted;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Cli {
    public static final String VERSION = "1.5.0";

    private static final long DEFAULT_PART_SIZE = 100L * 1024L * 1024L;
    private static final Pattern SIZE_PATTERN =
            Pattern.compile("^(\\d+)(B|KB|MB|GB|TB|K|M|G|T)?$");

    private Cli() {
    }

    public static int run(String[] rawArgs) {
        List<String> args = new ArrayList<>(Arrays.asList(rawArgs));
        boolean json = args.removeIf("--json"::equals);
        boolean jsonl = args.removeIf("--jsonl"::equals);
        boolean quiet = args.removeIf("--quiet"::equals);

        if (json && jsonl) {
            return fail("cli", "USAGE", "--json 与 --jsonl 不能同时使用", json, jsonl);
        }
        if (args.contains("--help") || args.contains("-h")) {
            printHelp();
            return 0;
        }
        if (args.contains("--version") || args.contains("-V")) {
            printVersion(json, jsonl);
            return 0;
        }
        if (args.isEmpty()) {
            printHelp();
            return 0;
        }

        String command = args.get(0);
        if ("cli".equals(command)) {
            args.remove(0);
            if (args.isEmpty()) {
                printHelp();
                return 0;
            }
            command = args.get(0);
        }
        if ("help".equals(command)) {
            printHelp();
            return 0;
        }
        if ("version".equals(command)) {
            printVersion(json, jsonl);
            return 0;
        }

        String effectiveCommand = switch (command) {
            case "merge" -> "merge";
            case "inspect" -> "inspect";
            case "verify" -> "verify";
            default -> "split";
        };
        List<String> rest = args.subList(1, args.size());
        try {
            return switch (command) {
                case "split" -> runSplit(rest, json, jsonl, quiet);
                case "merge" -> runMerge(rest, json, jsonl, quiet);
                case "inspect" -> runInspect(rest, json, jsonl, quiet);
                case "verify" -> runVerify(rest, json, jsonl, quiet);
                default -> {
                    if (command.startsWith("-")) {
                        throw new UsageException("未知选项：" + command);
                    }
                    yield runSplit(args, json, jsonl, quiet);
                }
            };
        } catch (UsageException e) {
            return fail(effectiveCommand, "USAGE", e.getMessage(), json, jsonl);
        } catch (PartedException e) {
            return fail(effectiveCommand, e.code, e.getMessage(), json, jsonl);
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return fail(effectiveCommand, "INTERNAL", message, json, jsonl);
        }
    }

    private static int runSplit(List<String> args, boolean json, boolean jsonl, boolean quiet)
            throws Exception {
        SplitOptions options = parseSplit(args);
        List<Path> sources = collectSources(options.sources);
        if (sources.isEmpty()) {
            throw new UsageException("请指定要拆分的文件");
        }
        if (options.outDir != null && sources.size() > 1) {
            Set<String> names = new HashSet<>();
            for (Path source : sources) {
                String name = source.getFileName() == null ? source.toString() : source.getFileName().toString();
                if (!names.add(name)) {
                    throw new UsageException("多个同名文件会写入同一输出目录：" + name);
                }
            }
        }

        StringBuilder filesJson = new StringBuilder();
        int succeeded = 0;
        int failed = 0;
        int feasible = 0;

        for (int i = 0; i < sources.size(); i++) {
            Path source = sources.get(i);
            if (jsonl) {
                emit("{\"event\":\"start\",\"command\":\"split\",\"path\":" + q(source.toString())
                        + ",\"index\":" + (i + 1) + ",\"total\":" + sources.size() + "}");
            } else if (!json && !quiet) {
                System.err.println("[" + (i + 1) + "/" + sources.size() + "] 拆分：" + source);
            }
            try {
                if (options.dryRun) {
                    DrySplit dry = planDrySplit(source, options);
                    if (json) {
                        appendJsonSeparator(filesJson);
                        filesJson.append(dry.json());
                    } else if (jsonl) {
                        emit(dry.jsonlEvent());
                    } else if (!quiet) {
                        System.out.println(dry.human());
                    }
                    if (dry.wouldSucceed) {
                        feasible++;
                    } else {
                        failed++;
                    }
                } else {
                    Splitter.Plan plan = Splitter.plan(source, options.partSize, options.outDir, options.overwrite);
                    Job job = new Job("split");
                    job.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
                    ProgressListener listener = jsonl
                            ? new JsonlProgress("split", source.toString(), plan.size)
                            : null;
                    Splitter.run(plan, job, listener);
                    PartHeader header = PartHeader.read(plan.target(1));
                    succeeded++;

                    if (json) {
                        appendJsonSeparator(filesJson);
                        appendSplitSuccess(filesJson, source, plan, header);
                    } else if (jsonl) {
                        emit(splitSuccessEvent(source, plan, header));
                    } else if (!quiet) {
                        System.out.println("完成：" + source);
                        System.out.println("  输出目录：" + plan.outputDir);
                        System.out.println("  分片：" + plan.partCount + "，大小：" + plan.size + " 字节");
                        System.out.println("  SHA-256：" + header.sha256);
                    }
                }
            } catch (PartedException e) {
                failed++;
                appendSplitError(filesJson, source, e.code, e.getMessage(), json, jsonl);
            } catch (Exception e) {
                failed++;
                String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                appendSplitError(filesJson, source, "INTERNAL", message, json, jsonl);
            }
        }

        boolean allOk = failed == 0;
        if (json) {
            System.out.println("{\"ok\":" + allOk
                    + ",\"command\":\"split\",\"dryRun\":" + options.dryRun
                    + ",\"partSize\":" + options.partSize
                    + ",\"total\":" + sources.size()
                    + ",\"succeeded\":" + (options.dryRun ? feasible : succeeded)
                    + ",\"failed\":" + failed
                    + (options.dryRun ? ",\"wouldSucceed\":" + feasible : "")
                    + ",\"files\":[" + filesJson + "]}");
        } else if (jsonl) {
            emit("{\"event\":\"done\",\"command\":\"split\",\"dryRun\":" + options.dryRun
                    + ",\"ok\":" + allOk
                    + ",\"total\":" + sources.size()
                    + ",\"succeeded\":" + (options.dryRun ? feasible : succeeded)
                    + ",\"failed\":" + failed + "}");
        }
        return allOk ? 0 : 1;
    }

    private static DrySplit planDrySplit(Path source, SplitOptions options) throws PartedException {
        Splitter.Plan plan = Splitter.plan(source, options.partSize, options.outDir, true);
        int existing = 0;
        for (int i = 1; i <= plan.partCount; i++) {
            if (Files.exists(plan.target(i))) {
                existing++;
            }
        }
        long required;
        try {
            required = Math.addExact(plan.size,
                    Math.multiplyExact((long) plan.partCount, PartHeader.HEADER_SIZE));
        } catch (ArithmeticException e) {
            required = Long.MAX_VALUE;
        }
        long free = DiskSpace.usableBytes(plan.outputDir);
        boolean dirInvalid = Files.exists(plan.outputDir) && !Files.isDirectory(plan.outputDir);
        boolean spaceOk = free <= 0 || free >= required;
        boolean wouldSucceed = !dirInvalid && spaceOk && (options.overwrite || existing == 0);
        return new DrySplit(source, plan, existing, required, free, dirInvalid, spaceOk, wouldSucceed);
    }

    private static int runMerge(List<String> args, boolean json, boolean jsonl, boolean quiet)
            throws Exception {
        MergeOptions options = parseMerge(args);
        if (options.parts.isEmpty()) {
            throw new UsageException("请指定要合并的分片");
        }
        List<Path> parts = toPaths(options.parts);

        if (options.dryRun) {
            Merger.Plan plan = Merger.plan(parts, options.output, true);
            boolean outputExists = Files.exists(plan.output);
            Path parent = plan.output.getParent();
            long free = DiskSpace.usableBytes(parent == null ? plan.output : parent);
            boolean spaceOk = free <= 0 || free >= plan.totalSize;
            boolean wouldSucceed = spaceOk && (options.overwrite || !outputExists);
            if (json) {
                System.out.println("{\"ok\":" + wouldSucceed + ",\"command\":\"merge\",\"dryRun\":true"
                        + ",\"outputPath\":" + q(plan.output.toString())
                        + ",\"partCount\":" + plan.partCount
                        + ",\"size\":" + plan.totalSize
                        + ",\"sha256\":" + q(plan.sha256)
                        + ",\"requiredBytes\":" + plan.totalSize
                        + ",\"freeBytes\":" + free
                        + ",\"outputExists\":" + outputExists
                        + ",\"wouldSucceed\":" + wouldSucceed + "}");
            } else if (jsonl) {
                emit("{\"event\":\"plan\",\"command\":\"merge\",\"outputPath\":" + q(plan.output.toString())
                        + ",\"partCount\":" + plan.partCount
                        + ",\"size\":" + plan.totalSize
                        + ",\"sha256\":" + q(plan.sha256)
                        + ",\"requiredBytes\":" + plan.totalSize
                        + ",\"freeBytes\":" + free
                        + ",\"outputExists\":" + outputExists
                        + ",\"wouldSucceed\":" + wouldSucceed + "}");
                emit("{\"event\":\"done\",\"command\":\"merge\",\"dryRun\":true,\"ok\":" + wouldSucceed + "}");
            } else if (!quiet) {
                System.out.println("计划合并 " + plan.partCount + " 个分片 → " + plan.output);
                System.out.println("  大小：" + plan.totalSize + " 字节；需要空间：" + humanBytes(plan.totalSize)
                        + "；可用空间：" + humanBytes(free));
                System.out.println("  输出已存在：" + (outputExists ? "是" : "否")
                        + "；" + (wouldSucceed ? "可以执行" : "当前不能执行（需 --overwrite 或空间不足）"));
            }
            return wouldSucceed ? 0 : 1;
        }

        if (jsonl) {
            emit("{\"event\":\"start\",\"command\":\"merge\"}");
        } else if (!json && !quiet) {
            System.err.println("合并 " + parts.size() + " 个分片…");
        }
        Merger.Plan plan = Merger.plan(parts, options.output, options.overwrite);
        Job job = new Job("merge");
        job.configure(plan.totalSize, plan.partCount,
                plan.output.getParent() == null ? "" : plan.output.getParent().toString(),
                plan.output.toString());
        ProgressListener listener = jsonl
                ? new JsonlProgress("merge", plan.output.toString(), plan.totalSize)
                : null;
        Merger.run(plan, job, listener);

        if (json) {
            System.out.println("{\"ok\":true,\"command\":\"merge\""
                    + ",\"outputPath\":" + q(plan.output.toString())
                    + ",\"size\":" + plan.totalSize
                    + ",\"partCount\":" + plan.partCount
                    + ",\"sha256\":" + q(plan.sha256)
                    + ",\"verified\":true}");
        } else if (jsonl) {
            emit("{\"event\":\"done\",\"command\":\"merge\",\"ok\":true"
                    + ",\"outputPath\":" + q(plan.output.toString())
                    + ",\"size\":" + plan.totalSize
                    + ",\"partCount\":" + plan.partCount
                    + ",\"sha256\":" + q(plan.sha256)
                    + ",\"verified\":true}");
        } else if (!quiet) {
            System.out.println("合并完成：" + plan.output);
            System.out.println("  大小：" + plan.totalSize + " 字节");
            System.out.println("  分片：" + plan.partCount);
            System.out.println("  SHA-256：" + plan.sha256);
            System.out.println("  SHA-256 校验通过");
        }
        return 0;
    }

    private static int runInspect(List<String> args, boolean json, boolean jsonl, boolean quiet)
            throws Exception {
        List<Path> paths = parseFileList(args, "请指定要查看的文件");
        String body = Inspector.inspect(paths, true);
        if (json) {
            System.out.println("{\"ok\":true,\"command\":\"inspect\"," + body.substring(1));
        } else if (jsonl) {
            System.out.println("{\"event\":\"result\",\"command\":\"inspect\",\"ok\":true," + body.substring(1));
        } else {
            for (Path path : paths) {
                printInspectHuman(path);
            }
        }
        return 0;
    }

    private static int runVerify(List<String> args, boolean json, boolean jsonl, boolean quiet)
            throws Exception {
        List<Path> paths = parseFileList(args, "请指定要校验的分片");
        Merger.Plan plan = Merger.plan(paths, null, true);
        Job job = new Job("verify");
        job.configure(plan.totalSize, plan.partCount, "", null);
        ProgressListener listener = jsonl
                ? new JsonlProgress("verify", null, plan.totalSize)
                : null;
        if (jsonl) {
            emit("{\"event\":\"start\",\"command\":\"verify\"}");
        } else if (!json && !quiet) {
            System.err.println("校验 " + plan.partCount + " 个分片…");
        }
        Merger.verify(plan, job, listener);
        if (json) {
            System.out.println("{\"ok\":true,\"command\":\"verify\""
                    + ",\"partCount\":" + plan.partCount
                    + ",\"size\":" + plan.totalSize
                    + ",\"sha256\":" + q(plan.sha256)
                    + ",\"originalName\":" + q(plan.originalName)
                    + ",\"verified\":true}");
        } else if (jsonl) {
            emit("{\"event\":\"done\",\"command\":\"verify\",\"ok\":true"
                    + ",\"partCount\":" + plan.partCount
                    + ",\"size\":" + plan.totalSize
                    + ",\"sha256\":" + q(plan.sha256)
                    + ",\"verified\":true}");
        } else if (!quiet) {
            System.out.println("校验通过：" + plan.partCount + " 个分片，"
                    + plan.totalSize + " 字节");
            System.out.println("  SHA-256：" + plan.sha256);
        }
        return 0;
    }

    private static void appendSplitSuccess(StringBuilder sb, Path source, Splitter.Plan plan,
                                           PartHeader header) {
        sb.append("{\"path\":").append(q(source.toString()))
                .append(",\"ok\":true,\"outputDir\":").append(q(plan.outputDir.toString()))
                .append(",\"partCount\":").append(plan.partCount)
                .append(",\"size\":").append(plan.size)
                .append(",\"sha256\":").append(q(header.sha256))
                .append(",\"parts\":[");
        for (int part = 1; part <= plan.partCount; part++) {
            if (part > 1) {
                sb.append(',');
            }
            sb.append(q(plan.target(part).toString()));
        }
        sb.append("]}");
    }

    private static String splitSuccessEvent(Path source, Splitter.Plan plan, PartHeader header) {
        return "{\"event\":\"file\",\"command\":\"split\",\"path\":" + q(source.toString())
                + ",\"ok\":true,\"outputDir\":" + q(plan.outputDir.toString())
                + ",\"partCount\":" + plan.partCount
                + ",\"size\":" + plan.size
                + ",\"sha256\":" + q(header.sha256) + "}";
    }

    private static void appendSplitError(StringBuilder sb, Path source, String code,
                                         String message, boolean json, boolean jsonl) {
        if (jsonl) {
            emit("{\"event\":\"file\",\"command\":\"split\",\"path\":" + q(source.toString())
                    + ",\"ok\":false,\"error\":{\"code\":" + q(code)
                    + ",\"message\":" + q(message) + "}}");
            return;
        }
        if (!json) {
            System.err.println("失败：" + source + "：" + message);
            return;
        }
        appendJsonSeparator(sb);
        sb.append("{\"path\":").append(q(source.toString()))
                .append(",\"ok\":false,\"error\":{\"code\":").append(q(code))
                .append(",\"message\":").append(q(message)).append("}}");
    }

    private static void appendJsonSeparator(StringBuilder sb) {
        if (sb.length() > 0) {
            sb.append(',');
        }
    }

    private static void printInspectHuman(Path path) {
        try {
            PartHeader header = PartHeader.read(path);
            System.out.println("[part] " + path);
            System.out.println("  序号：" + header.partIndex + "/" + header.partCount
                    + "，本片数据：" + header.payloadLength + " 字节，原大小：" + header.totalSize + " 字节");
            System.out.println("  SHA-256：" + header.sha256);
            System.out.println("  原文件名：" + header.originalName);
        } catch (PartedException e) {
            if (Files.isRegularFile(path)) {
                try {
                    System.out.println("[file] " + path + "，大小：" + Files.size(path) + " 字节");
                } catch (Exception ignored) {
                    System.out.println("[error] " + path);
                }
            } else {
                System.out.println("[missing] " + path + "：" + e.getMessage());
            }
        }
    }

    private static SplitOptions parseSplit(List<String> args) throws UsageException {
        SplitOptions options = new SplitOptions();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ("--overwrite".equals(arg) || "-f".equals(arg)) {
                options.overwrite = true;
            } else if ("--dry-run".equals(arg)) {
                options.dryRun = true;
            } else if ("--size".equals(arg)) {
                options.partSize = parseSize(nextValue(args, ++i, "--size"));
            } else if (arg.startsWith("--size=")) {
                options.partSize = parseSize(arg.substring("--size=".length()));
            } else if ("--out".equals(arg)) {
                options.outDir = toPath(nextValue(args, ++i, "--out"));
            } else if (arg.startsWith("--out=")) {
                options.outDir = toPath(arg.substring("--out=".length()));
            } else if ("--".equals(arg)) {
                for (int j = i + 1; j < args.size(); j++) {
                    options.sources.add(args.get(j));
                }
                break;
            } else if (arg.startsWith("-")) {
                throw new UsageException("未知选项：" + arg);
            } else {
                options.sources.add(arg);
            }
        }
        if (options.sources.isEmpty()) {
            throw new UsageException("请指定要拆分的文件");
        }
        return options;
    }

    private static MergeOptions parseMerge(List<String> args) throws UsageException {
        MergeOptions options = new MergeOptions();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ("--overwrite".equals(arg) || "-f".equals(arg)) {
                options.overwrite = true;
            } else if ("--dry-run".equals(arg)) {
                options.dryRun = true;
            } else if ("--output".equals(arg) || "--out".equals(arg) || "-o".equals(arg)) {
                options.output = toPath(nextValue(args, ++i, arg));
            } else if (arg.startsWith("--output=")) {
                options.output = toPath(arg.substring("--output=".length()));
            } else if (arg.startsWith("--out=")) {
                options.output = toPath(arg.substring("--out=".length()));
            } else if ("--".equals(arg)) {
                for (int j = i + 1; j < args.size(); j++) {
                    options.parts.add(args.get(j));
                }
                break;
            } else if (arg.startsWith("-")) {
                throw new UsageException("未知选项：" + arg);
            } else {
                options.parts.add(arg);
            }
        }
        return options;
    }

    private static List<Path> parseFileList(List<String> args, String emptyMessage) throws UsageException {
        List<Path> paths = new ArrayList<>();
        boolean endOfOptions = false;
        for (String arg : args) {
            if (!endOfOptions && "--".equals(arg)) {
                endOfOptions = true;
                continue;
            }
            if (!endOfOptions && arg.startsWith("-")) {
                throw new UsageException("未知选项：" + arg);
            }
            paths.add(toPath(arg));
        }
        if (paths.isEmpty()) {
            throw new UsageException(emptyMessage);
        }
        return paths;
    }

    private static List<Path> collectSources(List<String> raw) throws UsageException {
        LinkedHashMap<String, Path> unique = new LinkedHashMap<>();
        for (String value : raw) {
            Path path = toPath(value).toAbsolutePath().normalize();
            String key = path.toString();
            if (isWindows()) {
                key = key.toLowerCase(Locale.ROOT);
            }
            unique.putIfAbsent(key, path);
        }
        return new ArrayList<>(unique.values());
    }

    private static List<Path> toPaths(List<String> raw) throws UsageException {
        List<Path> paths = new ArrayList<>(raw.size());
        for (String value : raw) {
            paths.add(toPath(value));
        }
        return paths;
    }

    private static Path toPath(String value) throws UsageException {
        try {
            return Path.of(stripQuotes(value));
        } catch (InvalidPathException e) {
            throw new UsageException("无效路径：" + value);
        }
    }

    private static String stripQuotes(String value) {
        String result = value == null ? "" : value;
        while (result.length() >= 2 && result.startsWith("\"") && result.endsWith("\"")) {
            result = result.substring(1, result.length() - 1);
        }
        return result;
    }

    private static String nextValue(List<String> args, int index, String option) throws UsageException {
        if (index >= args.size()) {
            throw new UsageException(option + " 缺少参数");
        }
        return args.get(index);
    }

    private static long parseSize(String value) throws UsageException {
        Matcher matcher = SIZE_PATTERN.matcher(stripQuotes(value).trim().toUpperCase(Locale.ROOT));
        if (!matcher.matches()) {
            throw new UsageException("无效的分片大小：" + value);
        }
        long number;
        try {
            number = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            throw new UsageException("无效的分片大小：" + value);
        }
        String unit = matcher.group(2);
        long multiplier = 1L;
        if (unit != null) {
            multiplier = switch (unit.charAt(0)) {
                case 'K' -> 1024L;
                case 'M' -> 1024L * 1024L;
                case 'G' -> 1024L * 1024L * 1024L;
                case 'T' -> 1024L * 1024L * 1024L * 1024L;
                default -> 1L;
            };
        }
        try {
            long bytes = Math.multiplyExact(number, multiplier);
            if (bytes <= 0) {
                throw new ArithmeticException("non-positive");
            }
            return bytes;
        } catch (ArithmeticException e) {
            throw new UsageException("分片大小超出范围：" + value);
        }
    }

    private static int fail(String command, String code, String message, boolean json, boolean jsonl) {
        String text = message == null ? "未知错误" : message;
        if (jsonl) {
            System.out.println("{\"event\":\"error\",\"command\":" + q(command) + ",\"error\":{\"code\":"
                    + q(code) + ",\"message\":" + q(text) + "}}");
        } else if (json) {
            System.out.println("{\"ok\":false,\"command\":" + q(command)
                    + ",\"error\":{\"code\":" + q(code)
                    + ",\"message\":" + q(text) + "}}");
        } else {
            System.err.println("错误：" + text);
        }
        if ("USAGE".equals(code)) {
            return 2;
        }
        if ("INTERNAL".equals(code)) {
            return 3;
        }
        return 1;
    }

    private static void printVersion(boolean json, boolean jsonl) {
        if (json || jsonl) {
            System.out.println("{\"ok\":true,\"command\":\"version\",\"version\":" + q(VERSION) + "}");
        } else {
            System.out.println("parted-cli " + VERSION);
        }
    }

    private static void printHelp() {
        System.out.println("Parted CLI " + VERSION);
        System.out.println("用法：");
        System.out.println("  parted-cli split <文件>... [--size 100MB] [--out 目录] [--overwrite] [--dry-run] [--json|--jsonl] [--quiet]");
        System.out.println("  parted-cli merge <分片>... [--output 文件] [--overwrite] [--dry-run] [--json|--jsonl] [--quiet]");
        System.out.println("  parted-cli inspect <文件>... [--json|--jsonl]");
        System.out.println("  parted-cli verify <分片>... [--json|--jsonl] [--quiet]");
        System.out.println("  parted-cli <文件> [--size ...]        # 简写，等同于 split");
        System.out.println("  parted-cli version | --version");
        System.out.println("  parted-cli help | --help");
        System.out.println();
        System.out.println("选项：");
        System.out.println("  --size <大小>     分片数据区大小，支持 B/KB/MB/GB/TB，默认 100MB");
        System.out.println("  --out <目录>      split 输出目录；默认写入各自源文件目录");
        System.out.println("  --output <文件>   merge 输出文件；默认使用分片旁的原始文件名");
        System.out.println("  --overwrite       覆盖已有分片或输出文件");
        System.out.println("  --dry-run         只输出计划、空间和冲突检查，不写文件");
        System.out.println("  --json            只输出一个 JSON 对象到 stdout");
        System.out.println("  --jsonl           逐行输出 JSON 事件（start/progress/file/done）");
        System.out.println("  --quiet           不输出人类可读的进度信息");
        System.out.println();
        System.out.println("退出码：0 成功；1 处理失败；2 参数错误；3 内部错误");
    }

    private static String q(String value) {
        return Json.quoteAscii(value);
    }

    private static void emit(String json) {
        System.out.println(json);
    }

    private static String humanBytes(long bytes) {
        if (bytes < 0) {
            return "未知";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB", "PB"};
        double value = bytes;
        int index = -1;
        do {
            value /= 1024.0;
            index++;
        } while (value >= 1024 && index < units.length - 1);
        return String.format(Locale.ROOT, "%.2f %s", value, units[index]);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static final class SplitOptions {
        long partSize = DEFAULT_PART_SIZE;
        Path outDir;
        boolean overwrite;
        boolean dryRun;
        final List<String> sources = new ArrayList<>();
    }

    private static final class MergeOptions {
        Path output;
        boolean overwrite;
        boolean dryRun;
        final List<String> parts = new ArrayList<>();
    }

    private static final class DrySplit {
        final Path source;
        final Splitter.Plan plan;
        final int existing;
        final long required;
        final long free;
        final boolean dirInvalid;
        final boolean spaceOk;
        final boolean wouldSucceed;

        DrySplit(Path source, Splitter.Plan plan, int existing, long required, long free,
                 boolean dirInvalid, boolean spaceOk, boolean wouldSucceed) {
            this.source = source;
            this.plan = plan;
            this.existing = existing;
            this.required = required;
            this.free = free;
            this.dirInvalid = dirInvalid;
            this.spaceOk = spaceOk;
            this.wouldSucceed = wouldSucceed;
        }

        String json() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"path\":").append(q(source.toString()))
                    .append(",\"ok\":true,\"dryRun\":true")
                    .append(",\"outputDir\":").append(q(plan.outputDir.toString()))
                    .append(",\"partCount\":").append(plan.partCount)
                    .append(",\"size\":").append(plan.size)
                    .append(",\"partSize\":").append(plan.partSize)
                    .append(",\"requiredBytes\":").append(required)
                    .append(",\"freeBytes\":").append(free)
                    .append(",\"existingParts\":").append(existing)
                    .append(",\"outputDirInvalid\":").append(dirInvalid)
                    .append(",\"spaceOk\":").append(spaceOk)
                    .append(",\"wouldSucceed\":").append(wouldSucceed)
                    .append(",\"parts\":[");
            for (int part = 1; part <= plan.partCount; part++) {
                if (part > 1) {
                    sb.append(',');
                }
                sb.append(q(plan.target(part).toString()));
            }
            return sb.append("]}").toString();
        }

        String jsonlEvent() {
            return "{\"event\":\"plan\",\"command\":\"split\",\"path\":" + q(source.toString())
                    + ",\"outputDir\":" + q(plan.outputDir.toString())
                    + ",\"partCount\":" + plan.partCount
                    + ",\"size\":" + plan.size
                    + ",\"requiredBytes\":" + required
                    + ",\"freeBytes\":" + free
                    + ",\"existingParts\":" + existing
                    + ",\"wouldSucceed\":" + wouldSucceed + "}";
        }

        String human() {
            String status;
            if (dirInvalid) {
                status = "输出路径不是目录";
            } else if (!spaceOk) {
                status = "空间不足";
            } else if (!wouldSucceed) {
                status = "目标分片已存在（需 --overwrite）";
            } else {
                status = "可以执行";
            }
            return "计划：" + source + " → " + plan.outputDir
                    + "\n  " + plan.partCount + " 个分片，大小 " + plan.size + " 字节"
                    + "，已有 " + existing + " 个同名分片"
                    + "\n  需要空间：" + humanBytes(required) + "，可用：" + humanBytes(free)
                    + "；" + status;
        }
    }

    private static final class JsonlProgress implements ProgressListener {
        private final String command;
        private final String path;
        private long lastPrint;
        private int lastParts = -1;

        JsonlProgress(String command, String path, long total) {
            this.command = command;
            this.path = path;
        }

        @Override
        public void onProgress(long processedBytes, long totalBytes, int partsWritten, int partCount) {
            long now = System.currentTimeMillis();
            if (partsWritten == lastParts && processedBytes < totalBytes && now - lastPrint < 500L) {
                return;
            }
            lastParts = partsWritten;
            lastPrint = now;
            StringBuilder sb = new StringBuilder();
            sb.append("{\"event\":\"progress\",\"command\":").append(q(command));
            if (path != null) {
                sb.append(",\"path\":").append(q(path));
            }
            sb.append(",\"processed\":").append(processedBytes)
                    .append(",\"total\":").append(totalBytes)
                    .append(",\"partsWritten\":").append(partsWritten)
                    .append(",\"partCount\":").append(partCount)
                    .append('}');
            emit(sb.toString());
        }
    }

    private static final class UsageException extends Exception {
        UsageException(String message) {
            super(message);
        }
    }
}
