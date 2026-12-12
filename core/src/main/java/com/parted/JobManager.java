package com.parted;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class JobManager {
    public interface Work {
        void run(Job job) throws Exception;
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "parted-job");
        thread.setDaemon(false);
        return thread;
    });
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private Job active;

    public synchronized Job start(String type, long totalBytes, int partCount,
                                  String outputDir, String outputPath, Work work) throws PartedException {
        if (active != null) {
            throw new PartedException("BUSY", "已有任务正在进行，请等待当前任务完成");
        }
        Job job = new Job(type);
        job.configure(totalBytes, partCount, outputDir, outputPath);
        active = job;
        jobs.put(job.getId(), job);
        while (jobs.size() > 40) {
            Iterator<Map.Entry<String, Job>> it = jobs.entrySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            Map.Entry<String, Job> oldest = it.next();
            if (oldest.getValue() == active) {
                break;
            }
            it.remove();
        }
        executor.submit(() -> {
            try {
                work.run(job);
            } catch (PartedException e) {
                job.fail(e.code, e.getMessage());
            } catch (Throwable t) {
                String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                job.fail("INTERNAL", message);
            } finally {
                synchronized (JobManager.this) {
                    active = null;
                }
            }
        });
        return job;
    }

    public synchronized Job get(String id) {
        return jobs.get(id);
    }

    public synchronized void shutdown() {
        executor.shutdownNow();
    }
}
