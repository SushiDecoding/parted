package com.parted;

public final class JobControl {
    private final Object monitor = new Object();
    private boolean paused;
    private boolean cancelled;

    public void pause() {
        synchronized (monitor) {
            if (!cancelled) {
                paused = true;
            }
        }
    }

    public void resume() {
        synchronized (monitor) {
            paused = false;
            monitor.notifyAll();
        }
    }

    public void cancel() {
        synchronized (monitor) {
            cancelled = true;
            paused = false;
            monitor.notifyAll();
        }
    }

    public boolean isPaused() {
        synchronized (monitor) {
            return paused;
        }
    }

    public boolean isCancelled() {
        synchronized (monitor) {
            return cancelled;
        }
    }

    public void checkpoint() throws PartedException {
        synchronized (monitor) {
            while (paused && !cancelled) {
                try {
                    monitor.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new PartedException("CANCELLED", "任务已取消");
                }
            }
        }
        if (isCancelled()) {
            throw new PartedException("CANCELLED", "任务已取消");
        }
    }
}
