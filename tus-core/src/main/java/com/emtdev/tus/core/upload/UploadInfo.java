package com.emtdev.tus.core.upload;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * State of an upload as a store reports it. Immutable snapshot.
 *
 * @param id        upload id
 * @param offset    durably stored bytes
 * @param length    total length; empty while deferred
 * @param metadata  metadata as stored
 * @param kind      regular, partial or final
 * @param createdAt creation time
 * @param expiresAt current expiry, if the upload expires
 */
public record UploadInfo(String id,
                         long offset,
                         OptionalLong length,
                         UploadMetadata metadata,
                         UploadKind kind,
                         Instant createdAt,
                         Optional<Instant> expiresAt) {

    public UploadInfo {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(length, "length");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0");
        }
        if (length.isPresent() && offset > length.getAsLong()) {
            throw new IllegalArgumentException("offset " + offset + " exceeds length " + length.getAsLong());
        }
    }

    public boolean isLengthDeferred() {
        return length.isEmpty();
    }

    /** All bytes received (for a final upload: concatenation finished). */
    public boolean isComplete() {
        return length.isPresent() && offset == length.getAsLong();
    }

    public UploadInfo withOffset(long newOffset) {
        return new UploadInfo(id, newOffset, length, metadata, kind, createdAt, expiresAt);
    }

    public UploadInfo withLength(long newLength) {
        return new UploadInfo(id, offset, OptionalLong.of(newLength), metadata, kind, createdAt, expiresAt);
    }

    public UploadInfo withExpiresAt(Optional<Instant> newExpiresAt) {
        return new UploadInfo(id, offset, length, metadata, kind, createdAt, newExpiresAt);
    }
}
