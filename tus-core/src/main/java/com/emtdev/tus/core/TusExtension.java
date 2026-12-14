package com.emtdev.tus.core;

/**
 * Protocol extensions. An extension is offered when the core and the store support it and it was
 * not disabled on the server builder; {@code Tus-Extension} lists the offered ones in this order.
 */
public enum TusExtension {
    CREATION("creation"),
    CREATION_WITH_UPLOAD("creation-with-upload"),
    CREATION_DEFER_LENGTH("creation-defer-length"),
    EXPIRATION("expiration"),
    CHECKSUM("checksum"),
    CHECKSUM_TRAILER("checksum-trailer"),
    TERMINATION("termination"),
    CONCATENATION("concatenation"),
    CONCATENATION_UNFINISHED("concatenation-unfinished");

    private final String headerValue;

    TusExtension(String headerValue) {
        this.headerValue = headerValue;
    }

    /** Name as it appears in {@code Tus-Extension}. */
    public String headerValue() {
        return headerValue;
    }
}
