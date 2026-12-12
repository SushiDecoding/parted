package com.parted;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Cli {
    public static final String VERSION = "1.3.0";

    private static final long DEFAULT_PART_SIZE = 100L * 1024L * 1024L;
    private static final Pattern SIZE_PATTERN =
            Pattern.compile("^(\\d+)(B|KB|MB|GB|TB|K|M|G|T)?$");

    private Cli() {
    }

    public static int run(String[] rawArgs) {
        List<String> args = new ArrayList<>(Arrays.asList(rawArgs));
        boolean json = args.removeIf("--json"::equals);

        if (args.contains("--help") || args.contains("-h")) {
            printHelp();
            return 0;
        }
        if (args.contains("--version") || args.contains("-V")) {
            printVersion(json);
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
            printVersion(json);
            return 0;
        }

        String effectiveCommand = switch (command) {
            case "merge" -> "merge";
            case "inspect" -> "inspect";
            default -> "split";
        };
        List<String> rest = args.subList(1, args.size());
        try {
            return switch (command) {
                case "split" -> runSplit(rest, json);
                case "merge" -> runMerge(rest, json);
                case "inspect" -> runInspect(rest, json);
                default -> {
                    if (command.startsWith("-")) {
                        throw new UsageException("未知选项：" + command);
                    }
                    yield runSplit(args, json);
                }
            };
        } catch (UsageException e) {
            return fail(effectiveCommand, "USAGE", e.getMessage(), json);
        } catch (PartedException e) {
            return fail(effectiveCommand, e.code, e.getMessage(), json);
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return fail(effectiveCommand, "INTERNAL", message, json);
        }
    }

    private static int runSplit(List<String> args, boolean json) throws Exception {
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

        for (int i = 0; i < sources.size(); i++) {
            Path source = sources.get(i);
            if (!json) {
                System.err.println("[" + (i + 1) + "/" + sources.size() + "] 拆分：" + source);
            }
            try {
                Splitter.Plan plan = Splitter.plan(source, options.partSize, options.outDir, options.overwrite);
                Job job = new Job("split");
                job.configure(plan.size, plan.partCount, plan.outputDir.toString(), null);
                Splitter.run(plan, job);
                PartHeader header = PartHeader.read(plan.target(1));

                if (!json) {
                    System.out.println("完成：" + source);
                    System.out.println("  输出目录：" + plan.outputDir);
                    System.out.println("  分片：" + plan.partCount + "，大小：" + plan.size + " 字节");
                    System.out.println("  SHA-256：" + header.sha256);
                } else {
                    if (filesJson.length() > 0) {
                        filesJson.append(',');
                    }
                    filesJson.append("{\"path\":").append(q(source.toString()))
                            .append(",\"ok\":true,\"outputDir\":").append(q(plan.outputDir.toString()))
                            .append(",\"partCount\":").append(plan.partCount)
                            .append(",\"size\":").append(plan.size)
                            .append(",\"sha256\":").append(q(header.sha256))
                            .append(",\"parts\":[");
                    for (int part = 1; part <= plan.partCount; part++) {
                        if (part > 1) {
                            filesJson.append(',');
                        }
                        filesJson.append(q(plan.target(part).toString()));
                    }
                    filesJson.append("]}");
                }
                succeeded++;
            } catch (PartedException e) {
                failed++;
                appendSplitError(filesJson, source, e.code, e.getMessage(), json);
            } catch (Exception e) {
                failed++;
                String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                appendSplitError(filesJson, source, "INTERNAL", message, json);
            }
        }

        if (json) {
            System.out.println("{\"ok\":" + (failed == 0)
                    + ",\"command\":\"split\",\"partSize\":" + options.partSize
                    + ",\"total\":" + sources.size()
                    + ",\"succeeded\":" + succeeded
                    + ",\"failed\":" + failed
                    + ",\"files\":[" + filesJson + "]}");
        }
        return failed == 0 ? 0 : 1;
    }

    private static void appendSplitError(StringBuilder filesJson, Path source, String code,
                                         String message, boolean json) {
        if (!json) {
            System.err.println("失败：" + source + "：" + message);
            return;
        }
        if (filesJson.length() > 0) {
            filesJson.append(',');
        }
        filesJson.append("{\"path\":").append(q(source.toString()))
                .append(",\"ok\":false,\"error\":{\"code\":").append(q(code))
                .append(",\"message\":").append(q(message)).append("}}");
    }

    private static int runMerge(List<String> args, boolean json) throws Exception {
        MergeOptions options = parseMerge(args);
        if (options.parts.isEmpty()) {
            throw new UsageException("请指定要合并的分片");
        }
        if (!json) {
            System.err.println("合并 " + options.parts.size() + " 个分片…");
        }
        Merger.Plan plan = Merger.plan(toPaths(options.parts), options.output, options.overwrite);
        Job job = new Job("merge");
        job.configure(plan.totalSize, plan.partCount,
                plan.output.getParent() == null ? "" : plan.output.getParent().toString(),
                plan.output.toString());
        Merger.run(plan, job);

        if (json) {
            System.out.println("{\"ok\":true,\"command\":\"merge\""
                    + ",\"outputPath\":" + q(plan.output.toString())
                    + ",\"size\":" + plan.totalSize
                    + ",\"partCount\":" + plan.partCount
                    + ",\"sha256\":" + q(plan.sha256)
                    + ",\"verified\":true}");
        } else {
            System.out.println("合并完成：" + plan.output);
            System.out.println("  大小：" + plan.totalSize + " 字节");
            System.out.println("  分片：" + plan.partCount);
            System.out.println("  SHA-256：" + plan.sha256);
            System.out.println("  SHA-256 校验通过");
        }
        return 0;
    }

    private static int runInspect(List<String> args, boolean json) throws Exception {
        List<Path> paths = parseInspect(args);
        String body = Inspector.inspect(paths, true);
        if (json) {
            System.out.println("{\"ok\":true,\"command\":\"inspect\"," + body.substring(1));
            return 0;
        }
        for (Path path : paths) {
            printInspectHuman(path);
        }
        return 0;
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
                } catch (IOException io) {
                    System.out.println("[error] " + path + "：" + io.getMessage());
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

    private static List<Path> parseInspect(List<String> args) throws UsageException {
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
            throw new UsageException("请指定要查看的文件");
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
            return Path.of(value);
        } catch (InvalidPathException e) {
            throw new UsageException("无效路径：" + value);
        }
    }

    private static String nextValue(List<String> args, int index, String option) throws UsageException {
        if (index >= args.size()) {
            throw new UsageException(option + " 缺少参数");
        }
        return args.get(index);
    }

    private static long parseSize(String value) throws UsageException {
        Matcher matcher = SIZE_PATTERN.matcher(value.trim().toUpperCase(Locale.ROOT));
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

    private static int fail(String command, String code, String message, boolean json) {
        String text = message == null ? "未知错误" : message;
        if (json) {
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

    private static void printVersion(boolean json) {
        if (json) {
            System.out.println("{\"ok\":true,\"command\":\"version\",\"version\":" + q(VERSION) + "}");
        } else {
            System.out.println("parted-cli " + VERSION);
        }
    }

    private static void printHelp() {
        System.out.println("Parted CLI " + VERSION);
        System.out.println("用法：");
        System.out.println("  parted-cli split <文件>... [--size 100MB] [--out 目录] [--overwrite] [--json]");
        System.out.println("  parted-cli merge <分片>... [--output 文件] [--overwrite] [--json]");
        System.out.println("  parted-cli inspect <文件>... [--json]");
        System.out.println("  parted-cli <文件> [--size ...]        # 简写，等同于 split");
        System.out.println("  parted-cli version | --version");
        System.out.println("  parted-cli help | --help");
        System.out.println();
        System.out.println("选项：");
        System.out.println("  --size <大小>     分片数据区大小，支持 B/KB/MB/GB/TB，默认 100MB");
        System.out.println("  --out <目录>      split 输出目录；默认写入各自源文件目录");
        System.out.println("  --output <文件>   merge 输出文件；默认使用分片旁的原始文件名");
        System.out.println("  --overwrite       覆盖已有分片或输出文件");
        System.out.println("  --json            只输出一个 JSON 对象到 stdout，适合脚本/Agent");
        System.out.println();
        System.out.println("退出码：0 成功；1 处理失败；2 参数错误；3 内部错误");
    }

    private static String q(String value) {
        return Json.quoteAscii(value);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static final class SplitOptions {
        long partSize = DEFAULT_PART_SIZE;
        Path outDir;
        boolean overwrite;
        final List<String> sources = new ArrayList<>();
    }

    private static final class MergeOptions {
        Path output;
        boolean overwrite;
        final List<String> parts = new ArrayList<>();
    }

    private static final class UsageException extends Exception {
        UsageException(String message) {
            super(message);
        }
    }
}
