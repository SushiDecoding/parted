package com.parted;

@FunctionalInterface
public interface ProgressListener {
    void onProgress(long processedBytes, long totalBytes, int partsWritten, int partCount);
}
