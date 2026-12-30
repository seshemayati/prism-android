package com.sepehr.prism.engine;

/** Common control surface for every download kind (HTTP engine and the
 *  Phase 3 protocol runners: HLS, DASH, FTP/FTPS, BitTorrent), so Manager,
 *  queues, scheduler, notifications and the foreground service treat them
 *  exactly alike. */
public interface Runner {
    void start();
    void pause();
    void cancel();
    /** Pause/cancel requested but the runner thread has not stopped yet.
     *  Manager uses this to remember a Resume tap that arrives while the
     *  previous run is still winding down instead of dropping it. */
    default boolean isPausing() { return false; }
    void join(long timeoutMs) throws InterruptedException;
    boolean isRunning();
    long downloaded();
    long speedBps();
    int activeConnections();
    void setSpeedLimit(long bps);
}
