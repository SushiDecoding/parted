package com.parted;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

public final class Merger {
    public static final class Plan {
        public final List<Path> parts = new ArrayList<>();
        public final TreeMap<Integer, PartHeader> headers = new TreeMap<>();
        public final String sha256;
        public final long totalSize;
        public final int partCount;
        public final long partSize;
        public final Path output;
        public final String originalName;

        private Plan(String sha256, long totalSize, int partCount, long partSize,
                     Path output, String originalName) {
            this.sha256 = sha256;
            this.totalSize = totalSize;
            this.partCount = partCount;
            this.partSize = partSize;
            this.output = output;
            this.originalName = originalName;
        }
    }

    private Merger() {
    }

    public static Plan plan(List<Path> rawPaths, Path outputPath, boolean overwrite) throws PartedException {
        if (rawPaths == null || rawPaths.isEmpty()) {
            throw new PartedException("INVALID_ARGUMENT", "没有可合并的分片");
        }
        TreeMap<Integer, Path> byIndex = new TreeMap<>();
        List<Integer> duplicates = new ArrayList<>();
        Map<Integer, Long> payloads = new HashMap<>();
        String sha256 = null;
        long totalSize = -1;
        long partSize = -1;
        int partCount = -1;
        String originalName = null;
        Path first = null;

        for (Path raw : rawPaths) {
            Path path = raw.toAbsolutePath().normalize();
            if (!Files.exists(path)) {
                throw new PartedException("NOT_FOUND", "分片不存在：" + path);
            }
            if (!Files.isRegularFile(path)) {
                throw new PartedException("INVALID_ARGUMENT", "不是普通文件：" + path);
            }
            long fileSize;
            try {
                fileSize = Files.size(path);
            } catch (IOException e) {
                throw new PartedException("IO_ERROR", "无法读取分片大小：" + path.getFileName(), e);
            }
            if (fileSize < PartHeader.HEADER_SIZE) {
                throw new PartedException("INVALID_PART", "文件太小，不是有效的分片：" + path.getFileName());
            }
            PartHeader header = PartHeader.read(path);
            if (fileSize != PartHeader.HEADER_SIZE + header.payloadLength) {
                throw new PartedException("INCOMPLETE_PART",
                        "分片数据不完整：" + path.getFileName() + "（应为 "
                                + (PartHeader.HEADER_SIZE + header.payloadLength) + " 字节，实际 " + fileSize + " 字节）");
            }
            if (sha256 == null) {
                sha256 = header.sha256;
                totalSize = header.totalSize;
                partSize = header.partSize;
                partCount = header.partCount;
                originalName = header.originalName;
                first = path;
            } else if (!sha256.equalsIgnoreCase(header.sha256)
                    || totalSize != header.totalSize
                    || partCount != header.partCount
                    || partSize != header.partSize) {
                throw new PartedException("PART_MISMATCH",
                        "所选分片不属于同一个原始文件：" + path.getFileName());
            }
            if (byIndex.containsKey(header.partIndex)) {
                duplicates.add(header.partIndex);
            } else {
                byIndex.put(header.partIndex, path);
                payloads.put(header.partIndex, header.payloadLength);
            }
        }
        if (!duplicates.isEmpty()) {
            duplicates.sort(Comparator.naturalOrder());
            throw new PartedException("DUPLICATE_PARTS",
                    "存在重复的分片序号：" + joinInts(duplicates) + "。请移除多余的分片文件");
        }
        List<Integer> missing = new ArrayList<>();
        for (int i = 1; i <= partCount; i++) {
            if (!byIndex.containsKey(i)) {
                missing.add(i);
            }
        }
        if (!missing.isEmpty()) {
            throw new PartedException("MISSING_PARTS",
                    "缺少 " + missing.size() + " 个分片：" + joinInts(missing));
        }
        long sum = 0;
        try {
            for (long payload : payloads.values()) {
                sum = Math.addExact(sum, payload);
            }
        } catch (ArithmeticException e) {
            throw new PartedException("PART_MISMATCH", "分片总大小溢出，文件头数据无效");
        }
        if (sum != totalSize) {
            throw new PartedException("PART_MISMATCH",
                    "分片数据总大小（" + sum + " 字节）与文件头记录的总大小（" + totalSize + " 字节）不一致");
        }

        Path output;
        if (outputPath == null) {
            Path dir = first.getParent();
            output = dir.resolve(sanitizeFileName(originalName));
        } else {
            output = outputPath.toAbsolutePath().normalize();
        }
        for (Path part : byIndex.values()) {
            if (samePath(part, output)) {
                throw new PartedException("INVALID_ARGUMENT", "输出文件不能覆盖输入的分片");
            }
        }
        if (Files.exists(output) && !overwrite) {
            throw new PartedException("OUTPUT_EXISTS", "输出文件已存在：" + output);
        }
        Path parent = output.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new PartedException("IO_ERROR", "无法创建输出目录：" + e.getMessage(), e);
            }
        }

        Plan plan = new Plan(sha256, totalSize, partCount, partSize, output,
                originalName == null ? "" : originalName);
        for (Map.Entry<Integer, Path> entry : byIndex.entrySet()) {
            plan.parts.add(entry.getValue());
            plan.headers.put(entry.getKey(), PartHeader.read(entry.getValue()));
        }
        return plan;
    }

    public static void run(Plan plan, Job job) throws Exception {
        Path temp = plan.output.resolveSibling(plan.output.getFileName() + ".merging-"
                + Long.toHexString(System.nanoTime()));
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[1024 * 1024];
        long written = 0;
        try {
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), 1024 * 1024)) {
                for (int i = 0; i < plan.parts.size(); i++) {
                    PartHeader header = plan.headers.get(i + 1);
                    Path part = plan.parts.get(i);
                    try (InputStream in = new BufferedInputStream(Files.newInputStream(part), 1024 * 1024)) {
                        skipFully(in, PartHeader.HEADER_SIZE);
                        long remaining = header.payloadLength;
                        while (remaining > 0) {
                            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                            if (read < 0) {
                                throw new PartedException("INCOMPLETE_PART",
                                        "分片数据提前结束：" + part.getFileName());
                            }
                            digest.update(buffer, 0, read);
                            out.write(buffer, 0, read);
                            remaining -= read;
                            written += read;
                            job.progress(written, i);
                        }
                    }
                    job.progress(written, i + 1);
                }
            }
            String sha256 = PartHeader.toHex(digest.digest());
            if (!sha256.equalsIgnoreCase(plan.sha256)) {
                throw new PartedException("SHA_MISMATCH",
                        "SHA-256 校验失败：合并结果与文件头记录不一致，文件可能已损坏");
            }
            if (written != plan.totalSize) {
                throw new PartedException("SHA_MISMATCH",
                        "合并结果大小（" + written + " 字节）与文件头记录的总大小不一致");
            }
            if (Files.exists(plan.output)) {
                Files.move(temp, plan.output, StandardCopyOption.REPLACE_EXISTING);
            } else {
                try {
                    Files.move(temp, plan.output, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, plan.output);
                }
            }
            job.succeedMerge(sha256, written, plan.output.toString(), plan.partCount);
        } catch (Exception e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // best effort cleanup
            }
            throw e;
        }
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new IOException("无法跳过文件头");
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    public static String sanitizeFileName(String name) {
        String value = name == null ? "" : name.trim();
        value = value.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (value.isEmpty() || value.equals(".") || value.equals("..")) {
            value = "merged.bin";
        }
        if (value.matches("(?i)CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9](\\..*)?")) {
            value = "_" + value;
        }
        if (value.length() > 180) {
            value = value.substring(0, 180);
        }
        return value;
    }

    private static boolean samePath(Path a, Path b) {
        try {
            if (Files.exists(a) && Files.exists(b)) {
                return Files.isSameFile(a, b);
            }
        } catch (IOException ignored) {
            // fall through to string comparison
        }
        String sa = a.toAbsolutePath().normalize().toString();
        String sb = b.toAbsolutePath().normalize().toString();
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return sa.equalsIgnoreCase(sb);
        }
        return sa.equals(sb);
    }

    private static String joinInts(List<Integer> values) {
        StringBuilder sb = new StringBuilder();
        int shown = Math.min(values.size(), 20);
        for (int i = 0; i < shown; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(values.get(i));
        }
        if (values.size() > shown) {
            sb.append(" …");
        }
        return sb.toString();
    }
}
