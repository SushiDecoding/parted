package com.parted;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Fixed 512-byte header prepended to every .part file.
 *
 * <pre>
 * offset  size  field
 * 0       8     magic "PARTEDv1"
 * 8       2     format version (1 or 2)
 * 10      2     flags (reserved)
 * 12      4     part index (1-based)
 * 16      4     part count
 * 20      8     payload length of this part
 * 28      8     total size of the original file
 * 36      8     configured payload size per part
 * 44      32    SHA-256 of the original file
 * 76      2     original name length in bytes
 * 78      200   original file name (UTF-8)
 * 278     4     CRC32 of this part's payload (v2+)
 * 282     8     original file last-modified millis (v2+)
 * 290     218   reserved (zero)
 * 508     4     CRC32 of bytes 0..507
 * </pre>
 */
public final class PartHeader {
    public static final int HEADER_SIZE = 512;
    public static final int VERSION = 2;
    public static final byte[] MAGIC = {'P', 'A', 'R', 'T', 'E', 'D', 'v', '1'};
    private static final int NAME_OFFSET = 78;
    private static final int NAME_MAX = 200;
    private static final int PART_CRC_OFFSET = 278;
    private static final int MTIME_OFFSET = 282;
    private static final int CRC_OFFSET = 508;

    public final int version;
    public final int partIndex;
    public final int partCount;
    public final long payloadLength;
    public final long totalSize;
    public final long partSize;
    public final String sha256;
    public final String originalName;
    public final long partCrc32;
    public final long lastModified;

    public PartHeader(int version, int partIndex, int partCount, long payloadLength,
                      long totalSize, long partSize, String sha256, String originalName) {
        this(version, partIndex, partCount, payloadLength, totalSize, partSize, sha256,
                originalName, 0L, 0L);
    }

    public PartHeader(int version, int partIndex, int partCount, long payloadLength,
                      long totalSize, long partSize, String sha256, String originalName,
                      long partCrc32, long lastModified) {
        this.version = version;
        this.partIndex = partIndex;
        this.partCount = partCount;
        this.payloadLength = payloadLength;
        this.totalSize = totalSize;
        this.partSize = partSize;
        this.sha256 = sha256;
        this.originalName = originalName;
        this.partCrc32 = partCrc32;
        this.lastModified = lastModified;
    }

    public byte[] toBytes() {
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_SIZE);
        buffer.put(MAGIC);
        buffer.putShort((short) version);
        buffer.putShort((short) 0);
        buffer.putInt(partIndex);
        buffer.putInt(partCount);
        buffer.putLong(payloadLength);
        buffer.putLong(totalSize);
        buffer.putLong(partSize);
        buffer.put(fromHex(sha256));
        byte[] name = truncateUtf8(originalName == null ? "" : originalName, NAME_MAX);
        buffer.putShort((short) name.length);
        buffer.put(name);
        buffer.position(PART_CRC_OFFSET);
        buffer.putInt((int) partCrc32);
        buffer.putLong(lastModified);
        byte[] raw = buffer.array();
        CRC32 crc = new CRC32();
        crc.update(raw, 0, CRC_OFFSET);
        buffer.position(CRC_OFFSET);
        buffer.putInt((int) crc.getValue());
        return raw;
    }

    public static PartHeader parse(byte[] raw) throws PartedException {
        if (raw.length < HEADER_SIZE) {
            throw new PartedException("INVALID_PART", "文件太小，不是有效的 .part 分片");
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (raw[i] != MAGIC[i]) {
                throw new PartedException("INVALID_PART", "文件头标识不匹配，不是有效的 .part 分片");
            }
        }
        CRC32 crc = new CRC32();
        crc.update(raw, 0, CRC_OFFSET);
        int storedCrc = readInt(raw, CRC_OFFSET);
        if ((int) crc.getValue() != storedCrc) {
            throw new PartedException("INVALID_PART", "文件头校验失败，分片头可能已损坏");
        }
        ByteBuffer buffer = ByteBuffer.wrap(raw);
        buffer.position(8);
        int version = Short.toUnsignedInt(buffer.getShort());
        buffer.getShort();
        int index = buffer.getInt();
        int count = buffer.getInt();
        long payloadLength = buffer.getLong();
        long totalSize = buffer.getLong();
        long partSize = buffer.getLong();
        byte[] digest = new byte[32];
        buffer.get(digest);
        int nameLength = Short.toUnsignedInt(buffer.getShort());
        if (version < 1 || version > VERSION) {
            throw new PartedException("INVALID_PART", "不支持的分片格式版本：" + version);
        }
        if (count < 1) {
            throw new PartedException("INVALID_PART", "文件头中的分片总数为 0");
        }
        if (index < 1 || index > count) {
            throw new PartedException("INVALID_PART", "文件头中的分片序号超出范围");
        }
        if (payloadLength < 0 || totalSize < 0 || partSize < 0) {
            throw new PartedException("INVALID_PART", "文件头中的长度字段无效");
        }
        if (nameLength > NAME_MAX) {
            throw new PartedException("INVALID_PART", "文件头中的文件名过长");
        }
        long partCrc32 = 0L;
        long lastModified = 0L;
        if (version >= 2) {
            buffer.position(PART_CRC_OFFSET);
            partCrc32 = Integer.toUnsignedLong(buffer.getInt());
            lastModified = buffer.getLong();
        }
        String name = new String(raw, NAME_OFFSET, nameLength, StandardCharsets.UTF_8);
        return new PartHeader(version, index, count, payloadLength, totalSize, partSize,
                toHex(digest), name, partCrc32, lastModified);
    }

    public static PartHeader read(Path path) throws PartedException {
        try (InputStream in = Files.newInputStream(path)) {
            byte[] raw = in.readNBytes(HEADER_SIZE);
            return parse(raw);
        } catch (IOException e) {
            throw new PartedException("IO_ERROR",
                    "读取分片头失败：" + path.getFileName() + "（" + e.getMessage() + "）", e);
        }
    }

    public static void write(Path path, PartHeader header) throws IOException {
        byte[] raw = header.toBytes();
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(raw);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
    }

    public static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public static byte[] fromHex(String hex) {
        if (hex == null || hex.length() != 64) {
            throw new IllegalArgumentException("SHA-256 必须是 64 位十六进制字符串");
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 32; i++) {
            int high = Character.digit(hex.charAt(i * 2), 16);
            int low = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) {
                throw new IllegalArgumentException("SHA-256 包含非法字符");
            }
            out[i] = (byte) ((high << 4) | low);
        }
        return out;
    }

    private static int readInt(byte[] raw, int offset) {
        return ((raw[offset] & 0xFF) << 24)
                | ((raw[offset + 1] & 0xFF) << 16)
                | ((raw[offset + 2] & 0xFF) << 8)
                | (raw[offset + 3] & 0xFF);
    }

    private static byte[] truncateUtf8(String value, int maxBytes) {
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        if (encoded.length <= maxBytes) {
            return encoded;
        }
        int length = maxBytes;
        while (length > 0 && (encoded[length] & 0xC0) == 0x80) {
            length--;
        }
        byte[] out = new byte[length];
        System.arraycopy(encoded, 0, out, 0, length);
        return out;
    }

    public String displayIndex() {
        return String.format(Locale.ROOT, "%d/%d", partIndex, partCount);
    }
}
