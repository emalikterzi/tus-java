package com.emtdev.tus.core.upload;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Concatenation role of an upload. */
public sealed interface UploadKind {

    /** Value to echo in {@code Upload-Concat}; empty for regular uploads. */
    Optional<String> concatHeader();

    /** An ordinary upload. */
    record Regular() implements UploadKind {
        @Override
        public Optional<String> concatHeader() {
            return Optional.empty();
        }
    }

    /** {@code Upload-Concat: partial}. */
    record Partial() implements UploadKind {
        @Override
        public Optional<String> concatHeader() {
            return Optional.of("partial");
        }
    }

    /**
     * {@code Upload-Concat: final;...}.
     *
     * @param partialIds  resolved partial upload ids, in concatenation order; may repeat
     * @param headerValue the header exactly as the client sent it, echoed in {@code HEAD}
     */
    record Final(List<String> partialIds, String headerValue) implements UploadKind {
        public Final {
            partialIds = List.copyOf(partialIds);
            Objects.requireNonNull(headerValue, "headerValue");
            if (partialIds.isEmpty()) {
                throw new IllegalArgumentException("A final upload needs at least one partial upload");
            }
        }

        @Override
        public Optional<String> concatHeader() {
            return Optional.of(headerValue);
        }
    }

    UploadKind REGULAR = new Regular();
    UploadKind PARTIAL = new Partial();
}
