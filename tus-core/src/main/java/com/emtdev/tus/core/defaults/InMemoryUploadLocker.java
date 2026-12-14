package com.emtdev.tus.core.defaults;

import com.emtdev.tus.core.spi.UploadLock;
import com.emtdev.tus.core.spi.UploadLocker;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-local {@link UploadLocker}. Correct for a single server instance; use a distributed
 * locker when several instances share a store.
 * <p>
 * Waiters that request a release repeatedly ask the current holder, so a holder that registered its
 * callback a moment late is still asked; other waiters just wait. Entries are removed once nobody
 * holds or waits for them.
 */
public class InMemoryUploadLocker implements UploadLocker {

    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(25);

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    @Override
    public Optional<UploadLock> acquire(String uploadId, Duration timeout, boolean requestRelease,
                                        Runnable onReleaseRequested) throws InterruptedException {
        Entry entry = entries.compute(uploadId, (id, existing) -> {
            Entry e = existing != null ? existing : new Entry();
            e.users++;
            return e;
        });
        boolean acquired = false;
        try {
            acquired = entry.permit.tryAcquire(0, TimeUnit.NANOSECONDS); // honours fairness, unlike tryAcquire()
            long deadline = System.nanoTime() + timeout.toNanos();
            Runnable alreadyAsked = null;
            while (!acquired) {
                Runnable holder = entry.onReleaseRequested;
                if (requestRelease && holder != null && holder != alreadyAsked) {
                    alreadyAsked = holder;
                    try {
                        holder.run();
                    } catch (RuntimeException ignored) {
                        // the holder's problem; keep waiting
                    }
                }
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return Optional.empty();
                }
                acquired = entry.permit.tryAcquire(Math.min(left, POLL_NANOS), TimeUnit.NANOSECONDS);
            }
            entry.onReleaseRequested = onReleaseRequested;
            return Optional.of(new Lock(uploadId, entry));
        } finally {
            if (!acquired) {
                leave(uploadId);
            }
        }
    }

    /** Number of uploads currently locked or waited for; for tests and metrics. */
    public int activeLocks() {
        return entries.size();
    }

    private void leave(String uploadId) {
        entries.computeIfPresent(uploadId, (id, e) -> --e.users == 0 ? null : e);
    }

    private static final class Entry {
        final Semaphore permit = new Semaphore(1, true); // fair: the waiter that asked for release gets it
        volatile Runnable onReleaseRequested;
        int users; // guarded by ConcurrentHashMap.compute on this key
    }

    private final class Lock implements UploadLock {

        private final String uploadId;
        private final Entry entry;
        private final AtomicBoolean closed = new AtomicBoolean();

        Lock(String uploadId, Entry entry) {
            this.uploadId = uploadId;
            this.entry = entry;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                entry.onReleaseRequested = null;
                entry.permit.release();
                leave(uploadId);
            }
        }
    }
}
