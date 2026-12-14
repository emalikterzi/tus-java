package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.customize.ExpirationPolicy;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * {@link ExpirationPolicy}: incomplete partial uploads (pieces of a parallel upload) expire after a
 * short idle time, other incomplete uploads after a long one. Complete uploads never expire.
 */
public class KindBasedExpiration implements ExpirationPolicy {

    private final Duration partials;
    private final Duration others;

    public KindBasedExpiration(Duration partials, Duration others) {
        this.partials = partials;
        this.others = others;
    }

    @Override
    public Optional<Instant> expiresAt(UploadInfo upload, Instant now) {
        return Optional.of(now.plus(upload.kind() instanceof UploadKind.Partial ? partials : others));
    }
}
