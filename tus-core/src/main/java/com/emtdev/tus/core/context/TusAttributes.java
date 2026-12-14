package com.emtdev.tus.core.context;

/** Attributes the core itself puts on every request, for customization points and observers. */
public final class TusAttributes {

    /**
     * Correlation id of the request: the configured request-id header if it carried a safe value,
     * otherwise a generated one. Echoed in the response.
     */
    public static final AttributeKey<String> REQUEST_ID = AttributeKey.of("tus.requestId", String.class);

    /** What the request does, once routing resolved it. Absent for requests that were not routed. */
    public static final AttributeKey<TusOperation> OPERATION = AttributeKey.of("tus.operation", TusOperation.class);

    private TusAttributes() {
    }
}
