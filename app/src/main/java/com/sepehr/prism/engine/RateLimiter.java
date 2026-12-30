package com.sepehr.prism.engine;

import java.util.function.BooleanSupplier;

/** Token bucket, mirroring upstream prism-engine's hierarchical limiter.
 *  Rate 0 = unlimited. Workers acquire in <=16 KiB slices like upstream. */
public final class RateLimiter {
    private volatile long rate; // bytes/sec, 0 = unlimited
    private double tokens;
    private long lastNanos;

    public RateLimiter(long bytesPerSec) {
        this.rate = bytesPerSec;
        this.tokens = bytesPerSec;
        this.lastNanos = System.nanoTime();
    }

    public void setRate(long bytesPerSec) {
        synchronized (this) {
            rate = bytesPerSec;
            tokens = Math.min(tokens, Math.max(bytesPerSec, 0));
            lastNanos = System.nanoTime();
            notifyAll();
        }
    }

    public long rate() { return rate; }

    /** Blocks until {@code bytes} may pass. Returns false if interrupted. */
    public boolean acquire(int bytes) {
        return acquire(bytes, null);
    }

    /**
     * Blocks until {@code bytes} may pass, giving up (false) when
     * {@code stop} turns true — Pause must land even while a worker is
     * parked in the limiter at a tiny speed limit. Tokens may accumulate
     * up to the requested slice: capping them at the rate deadlocked
     * forever whenever the limit was below one slice (e.g. a 4 KiB/s
     * limit vs the engine's 16 KiB slices, or an HLS segment larger
     * than the per-second rate).
     */
    public boolean acquire(int bytes, BooleanSupplier stop) {
        if (rate <= 0) return true;
        synchronized (this) {
            while (rate > 0) {
                if (stop != null && stop.getAsBoolean()) return false;
                long now = System.nanoTime();
                double elapsed = (now - lastNanos) / 1e9;
                lastNanos = now;
                tokens = Math.min(Math.max(rate, bytes),
                        tokens + elapsed * rate);
                if (tokens >= bytes) { tokens -= bytes; return true; }
                double deficit = bytes - tokens;
                long waitMs = Math.max(1, (long) (deficit / rate * 1000));
                try { wait(Math.min(waitMs, 100)); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }
}
