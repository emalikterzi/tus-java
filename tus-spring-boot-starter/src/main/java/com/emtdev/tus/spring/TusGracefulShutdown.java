package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusServer;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;

/**
 * Calls {@link TusServer#shutdown(Duration)} when the application stops, before the web server's
 * own graceful shutdown: running uploads keep what they stored and answer 503, which clients retry
 * against another instance, instead of holding the shutdown until they finish. Replace it by
 * declaring a bean of this type.
 */
public class TusGracefulShutdown implements SmartLifecycle {

    private static final System.Logger LOG = System.getLogger(TusGracefulShutdown.class.getName());

    private final TusServer server;
    private final Duration timeout;
    private volatile boolean running;

    public TusGracefulShutdown(TusServer server, Duration timeout) {
        this.server = server;
        this.timeout = timeout;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        try {
            if (!server.shutdown(timeout)) {
                LOG.log(System.Logger.Level.WARNING, "tus requests still running after {0}", timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stops first: lifecycles stop from the highest phase down, the web server's are lower. */
    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE;
    }
}
