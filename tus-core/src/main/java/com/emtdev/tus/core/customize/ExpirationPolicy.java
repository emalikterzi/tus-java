package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.upload.UploadInfo;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Decides when an incomplete upload expires. Consulted on creation and after every {@code PATCH};
 * a changed value is persisted and returned in {@code Upload-Expires}. Completed uploads never
 * expire through this extension.
 */
@FunctionalInterface
public interface ExpirationPolicy {

    /**
     * @param upload the upload after the current operation
     * @param now    server clock
     * @return expiry, or empty for none
     */
    Optional<Instant> expiresAt(UploadInfo upload, Instant now);

    static ExpirationPolicy never() {
        return (upload, now) -> Optional.empty();
    }

    /** Fixed deadline counted from creation. */
    static ExpirationPolicy afterCreation(Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        return (upload, now) -> Optional.of(upload.createdAt().plus(ttl));
    }

    /** Sliding deadline, extended by every write. */
    static ExpirationPolicy afterLastActivity(Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        return (upload, now) -> Optional.of(now.plus(ttl));
    }
}
