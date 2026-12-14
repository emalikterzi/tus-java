package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusRequestContext;

import java.util.OptionalLong;

/**
 * Maximum upload size. The advertised value goes into {@code Tus-Max-Size}; the per-request value
 * is enforced on creation, on deferred-length declaration and while streaming deferred uploads
 * (returns {@code 413}). Override {@link #maxSize} for per-user quotas.
 */
public interface SizeLimitPolicy {

    /** Value for {@code Tus-Max-Size}; empty to omit the header. */
    OptionalLong advertisedMaxSize();

    /** Limit enforced for this request; defaults to {@link #advertisedMaxSize()}. */
    default OptionalLong maxSize(TusRequestContext context) {
        return advertisedMaxSize();
    }

    static SizeLimitPolicy unlimited() {
        return OptionalLong::empty;
    }

    static SizeLimitPolicy fixed(long maxBytes) {
        if (maxBytes < 0) {
            throw new IllegalArgumentException("maxBytes must be >= 0");
        }
        return () -> OptionalLong.of(maxBytes);
    }
}
