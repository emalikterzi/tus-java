package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.http.TusHeaders;

import java.util.Objects;

/**
 * Thrown from any customization point to answer with a specific status, e.g. {@code 401} with
 * {@code WWW-Authenticate}, {@code 403}, or {@code 400} for disallowed metadata. The core adds
 * protocol headers ({@code Tus-Resumable}) and does not change the state of the upload.
 */
public class TusRejectException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final transient TusHeaders headers;

    public TusRejectException(int status, String message) {
        this(status, message, TusHeaders.empty());
    }

    public TusRejectException(int status, String message, TusHeaders headers) {
        super(message);
        if (status < 400 || status > 599) {
            throw new IllegalArgumentException("Reject status must be 4xx or 5xx, got " + status);
        }
        this.status = status;
        this.headers = Objects.requireNonNull(headers, "headers");
    }

    public int status() {
        return status;
    }

    public TusHeaders headers() {
        return headers;
    }
}
