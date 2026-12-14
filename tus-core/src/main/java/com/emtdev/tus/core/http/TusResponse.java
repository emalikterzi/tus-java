package com.emtdev.tus.core.http;

import java.util.Objects;

/**
 * Response the core returns to an adapter. The adapter writes it as is.
 *
 * @param status  HTTP status, may be non-standard (e.g. {@code 460 Checksum Mismatch})
 * @param headers response headers
 * @param body    plain-text body; empty for none (always empty for HEAD and 204)
 * @param content binary body streamed by the adapter (downloads), or {@code null}; takes the place of
 *                {@code body}
 */
public record TusResponse(int status, TusHeaders headers, String body, ResponseContent content) {

    public TusResponse(int status, TusHeaders headers, String body) {
        this(status, headers, body, null);
    }

    public TusResponse {
        if (status < 100 || status > 999) {
            throw new IllegalArgumentException("Invalid status " + status);
        }
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(body, "body");
    }

    public static Builder status(int status) {
        return new Builder(status);
    }

    public Builder toBuilder() {
        Builder builder = new Builder(status);
        builder.headers = headers.toBuilder();
        builder.body = body;
        builder.content = content;
        return builder;
    }

    public static final class Builder {

        private final int status;
        private TusHeaders.Builder headers = TusHeaders.builder();
        private String body = "";
        private ResponseContent content;

        private Builder(int status) {
            this.status = status;
        }

        public Builder header(String name, String value) {
            headers.set(name, value);
            return this;
        }

        public Builder header(String name, long value) {
            return header(name, Long.toString(value));
        }

        public Builder addHeader(String name, String value) {
            headers.add(name, value);
            return this;
        }

        public Builder body(String body) {
            this.body = Objects.requireNonNull(body, "body");
            return this;
        }

        /** A streamed binary body, e.g. a download. */
        public Builder content(ResponseContent content) {
            this.content = content;
            return this;
        }

        public TusResponse build() {
            return new TusResponse(status, headers.build(), body, content);
        }
    }
}
