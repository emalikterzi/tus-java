package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.SizeLimitPolicy;

import java.util.OptionalLong;

/**
 * {@link SizeLimitPolicy}: {@code Tus-Max-Size} advertises the largest limit any user has; each
 * request is held to its own user's limit ({@code 413}).
 */
public class PerUserSizeLimit implements SizeLimitPolicy {

    private final long largest;

    public PerUserSizeLimit(long largest) {
        this.largest = largest;
    }

    @Override
    public OptionalLong advertisedMaxSize() {
        return OptionalLong.of(largest);
    }

    @Override
    public OptionalLong maxSize(TusRequestContext context) {
        return OptionalLong.of(context.attributes().get(User.ATTRIBUTE).map(User::maxUpload).orElse(largest));
    }
}
