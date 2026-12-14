package com.emtdev.tus.core.upload;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * A validated creation ({@code POST}) request, before an id exists. Listeners may return a
 * modified copy to change what gets created.
 *
 * @param length   {@code Upload-Length}; empty if deferred or for a final upload
 * @param metadata parsed {@code Upload-Metadata}
 * @param kind     regular, partial or final
 */
public record CreationRequest(OptionalLong length, UploadMetadata metadata, UploadKind kind) {

    public CreationRequest {
        Objects.requireNonNull(length, "length");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(kind, "kind");
    }

    public CreationRequest withMetadata(UploadMetadata metadata) {
        return new CreationRequest(length, metadata, kind);
    }
}
