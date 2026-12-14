package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.spi.UploadLock;
import com.emtdev.tus.core.spi.UploadLocker;

import java.time.Duration;
import java.util.Optional;

/**
 * {@link UploadLocker} decorator recording lock acquisitions, timeouts and release requests. Wrap
 * whatever locker the deployment needs: the in-memory default, {@code FileUploadLocker}, or a
 * distributed one.
 */
public class TimedUploadLocker implements UploadLocker {

    private final UploadLocker delegate;
    private final Metrics metrics;

    public TimedUploadLocker(UploadLocker delegate, Metrics metrics) {
        this.delegate = delegate;
        this.metrics = metrics;
    }

    @Override
    public Optional<UploadLock> acquire(String uploadId, Duration timeout, boolean requestRelease,
                                        Runnable onReleaseRequested) throws InterruptedException {
        long started = System.nanoTime();
        Optional<UploadLock> lock = delegate.acquire(uploadId, timeout, requestRelease, () -> {
            metrics.increment("locks.releaseRequested");
            onReleaseRequested.run();
        });
        metrics.increment(lock.isPresent() ? "locks.acquired" : "locks.timedOut");
        metrics.add("locks.waitMicros", (System.nanoTime() - started) / 1_000);
        return lock;
    }
}
