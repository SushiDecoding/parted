package com.parted;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

public final class Splitter {
    private static final int BUFFER_SIZE = 4 * 1024 * 1024;

    public static final class Plan {
        public final Path source;
        public final long size;
        public final long partSize;
        public final int partCount;
        public final long[] payloads;
        public final Path outputDir;
        public final String originalName;
        public final boolean overwrite;
        public final long lastModified;
        private final Path[] targets;

        private Plan(Path source, long size, long partSize, int partCount, long[] payloads,
                     Path outputDir, String originalName, boolean overwrite, long lastModified,
                     Path[] targets) {
            this.source = source;
            this.size = size;
            this.partSize = partSize;
            this.partCount = partCount;
            this.payloads = payloads;
            this.outputDir = outputDir;
            this.originalName = originalName;
            this.overwrite = overwrite;
            this.lastModified = lastModified;
            this.targets = targets;
        }

        public Path target(int index) {
            return targets[index - 1];
        }

        public Path tempPath(int index) {
            Path target = target(index);
            return target.resolveSibling(target.getFileName().toString() + ".parttmp");
        }

        public List<String> fileNames() {
            List<String> names = new ArrayList<>(targets.length);
            for (Path target : targets) {
                names.add(target.getFileName().toString());
            }
            return names;
        }
    }

    private Splitter() {
    }

    public static Plan plan(Path source, long partSize, Path outputDir, boolean overwrite) throws PartedException {
        if (partSize <= 0) {
            throw new PartedException("INVALID_ARGUMENT", "分片大小必须大于 0");
        }
        Path src = source.toAbsolutePath().normalize();
        if (!Files.exists(src)) {
            throw new PartedException("NOT_FOUND", "文件不存在：" + src);
        }
        if (!Files.isRegularFile(src)) {
            throw new PartedException("INVALID_ARGUMENT", "不是普通文件：" + src);
        }
        long size;
        long lastModified;
        try {
            size = Files.size(src);
            lastModified = Files.getLastModifiedTime(src).toMillis();
        } catch (IOException e) {
            throw new PartedException("IO_ERROR", "无法读取文件信息：" + e.getMessage(), e);
        }
        long countLong = size == 0 ? 1 : (size / partSize + (size % partSize == 0 ? 0 : 1));
        if (countLong > 1_000_000L) {
            throw new PartedException("INVALID_ARGUMENT", "分片数量过多，请增大分片大小");
        }
        int count = (int) countLong;
        Path dir = outputDir == null ? src.getParent() : outputDir.toAbsolutePath().normalize();
        if (dir == null) {
            dir = Path.of(".").toAbsolutePath().normalize();
        }
        String originalName = src.getFileName().toString();
        int width = Math.max(4, Integer.toString(count).length());
        long[] payloads = new long[count];
        Path[] targets = new Path[count];
        List<String> existing = new ArrayList<>();
        long offset = 0;
        for (int i = 1; i <= count; i++) {
            long payload = Math.min(partSize, size - offset);
            payloads[i - 1] = payload;
            offset += payload;
            String name = originalName + "."
                    + String.format(Locale.ROOT, "%0" + width + "d", i) + ".part";
            Path target = dir.resolve(name);
            targets[i - 1] = target;
            if (!overwrite && Files.exists(target)) {
                existing.add(target.getFileName().toString());
            }
        }
        if (!existing.isEmpty()) {
            throw new PartedException("OUTPUT_EXISTS",
                    "输出目录中已存在 " + existing.size() + " 个同名分片：" + summarize(existing));
        }
        return new Plan(src, size, partSize, count, payloads, dir, originalName, overwrite,
                lastModified, targets);
    }

    public static void run(Plan plan, Job job) throws Exception {
        run(plan, job, null);
    }

    public static void run(Plan plan, Job job, ProgressListener listener) throws Exception {
        try {
            Files.createDirectories(plan.outputDir);
        } catch (IOException e) {
            throw new PartedException("IO_ERROR", "无法创建输出目录：" + e.getMessage(), e);
        }
        long required;
        try {
            required = Math.addExact(plan.size,
                    Math.multiplyExact((long) plan.partCount, PartHeader.HEADER_SIZE));
        } catch (ArithmeticException e) {
            required = Long.MAX_VALUE;
        }
        DiskSpace.require(plan.outputDir, required);

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[BUFFER_SIZE];
        long[] partCrc = new long[plan.partCount];
        List<Path> temps = new ArrayList<>(plan.partCount);
        List<Path> renamed = new ArrayList<>(plan.partCount);
        long processed = 0;
        try {
            for (int i = 1; i <= plan.partCount; i++) {
                Files.deleteIfExists(plan.tempPath(i));
            }
            try (InputStream in = new BufferedInputStream(Files.newInputStream(plan.source), BUFFER_SIZE)) {
                for (int i = 1; i <= plan.partCount; i++) {
                    job.checkpoint();
                    Path temp = plan.tempPath(i);
                    temps.add(temp);
                    CRC32 crc = new CRC32();
                    long remaining = plan.payloads[i - 1];
                    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE), BUFFER_SIZE)) {
                        out.write(new byte[PartHeader.HEADER_SIZE]);
                        while (remaining > 0) {
                            job.checkpoint();
                            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                            if (read < 0) {
                                throw new PartedException("IO_ERROR", "读取源文件时意外结束，源文件可能已被修改");
                            }
                            digest.update(buffer, 0, read);
                            crc.update(buffer, 0, read);
                            out.write(buffer, 0, read);
                            remaining -= read;
                            processed += read;
                            job.progress(processed, i - 1);
                            if (listener != null) {
                                listener.onProgress(processed, plan.size, i - 1, plan.partCount);
                            }
                        }
                    }
                    partCrc[i - 1] = crc.getValue();
                    job.progress(processed, i);
                    if (listener != null) {
                        listener.onProgress(processed, plan.size, i, plan.partCount);
                    }
                }
                if (in.read() != -1) {
                    throw new PartedException("IO_ERROR", "源文件在拆分过程中被修改（大小增加）");
                }
            }
            job.checkpoint();
            String sha256 = PartHeader.toHex(digest.digest());
            for (int i = 1; i <= plan.partCount; i++) {
                PartHeader header = new PartHeader(PartHeader.VERSION, i, plan.partCount,
                        plan.payloads[i - 1], plan.size, plan.partSize, sha256, plan.originalName,
                        partCrc[i - 1], plan.lastModified);
                PartHeader.write(plan.tempPath(i), header);
            }
            job.checkpoint();
            for (int i = 1; i <= plan.partCount; i++) {
                Path temp = plan.tempPath(i);
                Path target = plan.target(i);
                try {
                    if (plan.overwrite) {
                        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        Files.move(temp, target);
                    }
                } catch (FileAlreadyExistsException e) {
                    throw new PartedException("OUTPUT_EXISTS", "目标分片已存在：" + target.getFileName());
                }
                renamed.add(target);
            }
            job.succeedSplit(sha256, plan.size, plan.partCount,
                    plan.outputDir.toString(), plan.fileNames());
        } catch (Exception e) {
            for (Path path : temps) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort cleanup
                }
            }
            for (Path path : renamed) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best effort cleanup
                }
            }
            throw e;
        }
    }

    private static String summarize(List<String> names) {
        int shown = Math.min(3, names.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(names.get(i));
        }
        if (names.size() > shown) {
            sb.append(" 等");
        }
        return sb.toString();
    }
}
