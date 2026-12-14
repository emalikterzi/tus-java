package com.emtdev.tus.core.spi;

import java.time.Duration;
import java.util.Optional;

/**
 * Exclusive per-upload lock. The core holds it from offset check to commit, which is what makes
 * the {@code 409 Conflict} guarantee hold across concurrent requests. A distributed implementation
 * (Redis, database) makes it hold across instances.
 */
public interface UploadLocker {

    /**
     * Acquires the lock, waiting up to {@code timeout}.
     *
     * @param requestRelease     whether to ask the current holder to let go: call its
     *                           {@code onReleaseRequested}, so it stops reading, commits what it has
     *                           and releases. The core asks when a client takes over an upload (PATCH,
     *                           DELETE), which lets a resume proceed while the server still holds a
     *                           dead connection. It does not ask for its own housekeeping (assembling
     *                           finals, expiration), which must never interrupt an upload in progress.
     * @param onReleaseRequested what this request does when someone asks it to let go; invoked on any
     *                           thread
     * @return the lock, or empty if it could not be acquired within {@code timeout}
     */
    Optional<UploadLock> acquire(String uploadId, Duration timeout, boolean requestRelease, Runnable onReleaseRequested)
            throws InterruptedException;
}
