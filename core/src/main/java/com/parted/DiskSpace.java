package com.parted;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public final class DiskSpace {
    private DiskSpace() {
    }

    public static long usableBytes(Path directory) {
        Path probe = directory.toAbsolutePath().normalize();
        try {
            if (Files.exists(probe) && !Files.isDirectory(probe)) {
                probe = probe.getParent();
            }
            Path current = probe;
            while (current != null && !Files.exists(current)) {
                current = current.getParent();
            }
            if (current == null) {
                return -1;
            }
            return Files.getFileStore(current).getUsableSpace();
        } catch (IOException e) {
            return -1;
        }
    }

    public static void require(Path directory, long requiredBytes) throws PartedException {
        long usable = usableBytes(directory);
        if (usable > 0 && usable < requiredBytes) {
            throw new PartedException("INSUFFICIENT_SPACE",
                    "目标磁盘空间不足：需要 " + requiredBytes + " 字节，可用 " + usable + " 字节");
        }
    }
}
