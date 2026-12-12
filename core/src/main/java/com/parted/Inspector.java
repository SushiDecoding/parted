package com.parted;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

public final class Inspector {
    private static final class Entry {
        String path;
        String name;
        String dir;
        String kind;
        String error;
        long size;
        PartHeader header;
    }

    private static final class Group {
        String sha256;
        String originalName;
        String dir;
        long totalSize;
        long partSize;
        int count;
        final TreeMap<Integer, Entry> parts = new TreeMap<>();
        final List<Integer> duplicates = new ArrayList<>();
    }

    private Inspector() {
    }

    public static String inspect(List<Path> rawPaths) {
        return inspect(rawPaths, false);
    }

    public static String inspect(List<Path> rawPaths, boolean asciiSafe) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (Path raw : rawPaths) {
            Path path = raw.toAbsolutePath().normalize();
            String key = path.toString();
            if (entries.containsKey(key)) {
                continue;
            }
            entries.put(key, inspectOne(path));
        }

        Map<String, Group> groups = new LinkedHashMap<>();
        for (Entry entry : entries.values()) {
            if (!"part".equals(entry.kind)) {
                continue;
            }
            String key = entry.header.sha256 + "|" + entry.header.partCount + "|"
                    + entry.header.totalSize + "|" + entry.header.partSize;
            Group group = groups.computeIfAbsent(key, ignored -> {
                Group g = new Group();
                g.sha256 = entry.header.sha256;
                g.originalName = entry.header.originalName;
                g.totalSize = entry.header.totalSize;
                g.partSize = entry.header.partSize;
                g.count = entry.header.partCount;
                g.dir = entry.dir;
                return g;
            });
            int index = entry.header.partIndex;
            if (group.parts.containsKey(index)) {
                group.duplicates.add(index);
            } else {
                group.parts.put(index, entry);
            }
        }

        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\"files\":[");
        boolean first = true;
        for (Entry entry : entries.values()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            appendEntry(sb, entry, asciiSafe);
        }
        sb.append("],\"groups\":[");
        first = true;
        for (Group group : groups.values()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            appendGroup(sb, group, asciiSafe);
        }
        sb.append("]}");
        return sb.toString();
    }

    private static Entry inspectOne(Path path) {
        Entry entry = new Entry();
        entry.path = path.toString();
        entry.name = path.getFileName() == null ? path.toString() : path.getFileName().toString();
        Path parent = path.getParent();
        entry.dir = parent == null ? "" : parent.toString();
        if (!Files.exists(path)) {
            entry.kind = "missing";
            entry.error = "文件不存在";
            return entry;
        }
        if (!Files.isRegularFile(path)) {
            entry.kind = "missing";
            entry.error = "不是普通文件";
            return entry;
        }
        try {
            entry.size = Files.size(path);
        } catch (IOException e) {
            entry.kind = "missing";
            entry.error = "无法读取文件大小";
            return entry;
        }
        boolean partExtension = entry.name.toLowerCase(Locale.ROOT).endsWith(".part");
        PartHeader header = null;
        String headerError = null;
        if (entry.size >= PartHeader.HEADER_SIZE) {
            try {
                header = PartHeader.read(path);
            } catch (PartedException e) {
                headerError = e.getMessage();
            }
        } else {
            headerError = "文件太小，不是有效的 .part 分片";
        }
        if (header != null) {
            entry.header = header;
            long expected = PartHeader.HEADER_SIZE + header.payloadLength;
            if (entry.size != expected) {
                entry.kind = "invalid-part";
                entry.error = "分片数据不完整：应为 " + expected + " 字节，实际 " + entry.size + " 字节";
            } else {
                entry.kind = "part";
            }
        } else if (partExtension) {
            entry.kind = "invalid-part";
            entry.error = headerError;
        } else {
            entry.kind = "file";
        }
        return entry;
    }

    private static void appendEntry(StringBuilder sb, Entry entry, boolean asciiSafe) {
        sb.append('{');
        sb.append("\"path\":").append(q(entry.path, asciiSafe)).append(',');
        sb.append("\"name\":").append(q(entry.name, asciiSafe)).append(',');
        sb.append("\"dir\":").append(q(entry.dir, asciiSafe)).append(',');
        sb.append("\"size\":").append(entry.size).append(',');
        sb.append("\"kind\":").append(q(entry.kind, asciiSafe)).append(',');
        sb.append("\"error\":").append(q(entry.error, asciiSafe)).append(',');
        sb.append("\"part\":");
        if (entry.header == null) {
            sb.append("null");
        } else {
            PartHeader h = entry.header;
            sb.append('{');
            sb.append("\"index\":").append(h.partIndex).append(',');
            sb.append("\"count\":").append(h.partCount).append(',');
            sb.append("\"totalSize\":").append(h.totalSize).append(',');
            sb.append("\"payloadLength\":").append(h.payloadLength).append(',');
            sb.append("\"partSize\":").append(h.partSize).append(',');
            sb.append("\"sha256\":").append(q(h.sha256, asciiSafe)).append(',');
            sb.append("\"originalName\":").append(q(h.originalName, asciiSafe)).append(',');
            sb.append("\"version\":").append(h.version).append(',');
            sb.append("\"partCrc32\":").append(h.partCrc32).append(',');
            sb.append("\"lastModified\":").append(h.lastModified);
            sb.append('}');
        }
        sb.append('}');
    }

    private static void appendGroup(StringBuilder sb, Group group, boolean asciiSafe) {
        List<Integer> indices = new ArrayList<>(group.parts.keySet());
        List<Integer> missing = new ArrayList<>();
        for (int i = 1; i <= group.count; i++) {
            if (!group.parts.containsKey(i)) {
                missing.add(i);
            }
        }
        List<Integer> duplicates = new ArrayList<>(group.duplicates);
        duplicates.sort(Integer::compareTo);
        long payloadBytes = 0;
        for (Entry entry : group.parts.values()) {
            payloadBytes += entry.header.payloadLength;
        }
        boolean sizeConsistent = missing.isEmpty() && duplicates.isEmpty()
                ? payloadBytes == group.totalSize : true;
        boolean complete = missing.isEmpty() && duplicates.isEmpty() && sizeConsistent;

        sb.append('{');
        sb.append("\"sha256\":").append(q(group.sha256, asciiSafe)).append(',');
        sb.append("\"originalName\":").append(q(group.originalName, asciiSafe)).append(',');
        sb.append("\"dir\":").append(q(group.dir, asciiSafe)).append(',');
        sb.append("\"totalSize\":").append(group.totalSize).append(',');
        sb.append("\"partSize\":").append(group.partSize).append(',');
        sb.append("\"count\":").append(group.count).append(',');
        sb.append("\"indices\":").append(Json.intArray(indices)).append(',');
        sb.append("\"missing\":").append(Json.intArray(missing)).append(',');
        sb.append("\"duplicates\":").append(Json.intArray(duplicates)).append(',');
        sb.append("\"payloadBytes\":").append(payloadBytes).append(',');
        sb.append("\"sizeConsistent\":").append(sizeConsistent).append(',');
        sb.append("\"complete\":").append(complete).append(',');
        sb.append("\"parts\":[");
        boolean first = true;
        for (Entry entry : group.parts.values()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('{');
            sb.append("\"path\":").append(q(entry.path, asciiSafe)).append(',');
            sb.append("\"name\":").append(q(entry.name, asciiSafe)).append(',');
            sb.append("\"index\":").append(entry.header.partIndex).append(',');
            sb.append("\"payloadLength\":").append(entry.header.payloadLength);
            sb.append('}');
        }
        sb.append("]}");
    }

    private static String q(String value, boolean asciiSafe) {
        return asciiSafe ? Json.quoteAscii(value) : Json.quote(value);
    }
}
