package com.parted;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class Job {
    public enum Status {
        RUNNING, SUCCESS, ERROR
    }

    private final String id = UUID.randomUUID().toString();
    private final String type;
    private final long startedAt = System.currentTimeMillis();

    private Status status = Status.RUNNING;
    private long totalBytes;
    private long processedBytes;
    private int partsWritten;
    private int partCount;
    private String outputDir;
    private String outputPath;

    private String errorCode;
    private String error;

    private String resultSha256;
    private long resultSize;
    private List<String> resultFiles = new ArrayList<>();
    private int verifiedParts;

    public Job(String type) {
        this.type = type;
    }

    public String getId() {
        return id;
    }

    public String getType() {
        return type;
    }

    public synchronized void configure(long totalBytes, int partCount, String outputDir, String outputPath) {
        this.totalBytes = totalBytes;
        this.partCount = partCount;
        this.outputDir = outputDir;
        this.outputPath = outputPath;
    }

    public synchronized void progress(long processedBytes, int partsWritten) {
        if (status != Status.RUNNING) {
            return;
        }
        this.processedBytes = processedBytes;
        this.partsWritten = partsWritten;
    }

    public synchronized void succeedSplit(String sha256, long totalSize, int count,
                                          String outputDir, List<String> files) {
        this.status = Status.SUCCESS;
        this.processedBytes = totalBytes;
        this.partsWritten = count;
        this.partCount = count;
        this.resultSha256 = sha256;
        this.resultSize = totalSize;
        this.outputDir = outputDir;
        this.resultFiles = new ArrayList<>(files);
    }

    public synchronized void succeedMerge(String sha256, long size, String outputPath, int parts) {
        this.status = Status.SUCCESS;
        this.processedBytes = totalBytes;
        this.partsWritten = parts;
        this.resultSha256 = sha256;
        this.resultSize = size;
        this.outputPath = outputPath;
        this.verifiedParts = parts;
    }

    public synchronized void fail(String code, String message) {
        if (status != Status.RUNNING) {
            return;
        }
        this.status = Status.ERROR;
        this.errorCode = code;
        this.error = message;
    }

    public synchronized String toJson() {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        sb.append("\"id\":").append(Json.quote(id)).append(',');
        sb.append("\"type\":").append(Json.quote(type)).append(',');
        sb.append("\"status\":").append(Json.quote(status.name().toLowerCase())).append(',');
        sb.append("\"startedAt\":").append(startedAt).append(',');
        sb.append("\"totalBytes\":").append(totalBytes).append(',');
        sb.append("\"processedBytes\":").append(processedBytes).append(',');
        sb.append("\"partsWritten\":").append(partsWritten).append(',');
        sb.append("\"partCount\":").append(partCount).append(',');
        sb.append("\"outputDir\":").append(Json.quote(outputDir)).append(',');
        sb.append("\"outputPath\":").append(Json.quote(outputPath)).append(',');
        sb.append("\"errorCode\":").append(Json.quote(errorCode)).append(',');
        sb.append("\"error\":").append(Json.quote(error)).append(',');
        sb.append("\"result\":");
        if (status != Status.SUCCESS) {
            sb.append("null");
        } else {
            sb.append('{');
            sb.append("\"sha256\":").append(Json.quote(resultSha256)).append(',');
            sb.append("\"size\":").append(resultSize).append(',');
            sb.append("\"verified\":").append("merge".equals(type)).append(',');
            if ("split".equals(type)) {
                sb.append("\"outputDir\":").append(Json.quote(outputDir)).append(',');
                sb.append("\"partCount\":").append(partCount).append(',');
                sb.append("\"files\":").append(Json.stringArray(resultFiles));
            } else {
                sb.append("\"outputPath\":").append(Json.quote(outputPath)).append(',');
                sb.append("\"partCount\":").append(verifiedParts);
            }
            sb.append('}');
        }
        sb.append('}');
        return sb.toString();
    }
}
