package com.emtdev.tus.core.upload;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * What the core asks a store to create.
 *
 * @param id        upload id from the {@code UploadIdGenerator}
 * @param length    total length; empty when deferred (for a final upload: the sum of its partials)
 * @param metadata  metadata to keep and echo
 * @param kind      regular, partial or final
 * @param createdAt creation time from the server clock
 * @param expiresAt expiry from the {@code ExpirationPolicy}, if any
 */
public record UploadSpec(String id,
                         OptionalLong length,
                         UploadMetadata metadata,
                         UploadKind kind,
                         Instant createdAt,
                         Optional<Instant> expiresAt) {

    public UploadSpec {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(length, "length");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
