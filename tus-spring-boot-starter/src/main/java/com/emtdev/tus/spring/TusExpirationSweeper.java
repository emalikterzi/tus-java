package com.emtdev.tus.spring;

import com.emtdev.tus.core.TusExtension;
import com.emtdev.tus.core.TusServer;
import org.springframework.context.SmartLifecycle;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Removes expired uploads every {@code tus.expiration.sweep-interval}, when the server offers the
 * expiration extension. Replace it by declaring a bean of this type.
 */
public class TusExpirationSweeper implements SmartLifecycle {

    private static final System.Logger LOG = System.getLogger(TusExpirationSweeper.class.getName());

    private final TusServer server;
    private final Duration interval;
    private final int batch;
    private ScheduledExecutorService scheduler;

    public TusExpirationSweeper(TusServer server, Duration interval, int batch) {
        this.server = server;
        this.interval = interval;
        this.batch = batch;
    }

    @Override
    public synchronized void start() {
        if (scheduler != null || !server.extensions().contains(TusExtension.EXPIRATION)) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("tus-expiration").factory());
        scheduler.scheduleWithFixedDelay(this::sweep, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** One sweep; public for applications that schedule it themselves. */
    public int sweep() {
        try {
            return server.expireUploads(batch);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Expiration sweep failed", e);
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }

    @Override
    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return scheduler != null;
    }
}
