package com.emtdev.tus.core;

import com.emtdev.tus.core.customize.ResponseCustomizer;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusResponse;

import java.util.Locale;

/** Mutable response handed to {@link ResponseCustomizer}s; guards protocol-owned headers. */
final class ResponseView implements ResponseCustomizer.Response {

    private final int status;
    private final TusHeaders.Builder headers;
    private String body;
    private final com.emtdev.tus.core.http.ResponseContent content;

    ResponseView(TusResponse response) {
        this.status = response.status();
        this.headers = response.headers().toBuilder();
        this.body = response.body();
        this.content = response.content();
    }

    static boolean isProtocolHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("tus-") || lower.startsWith("upload-")
                || lower.equals("location") || lower.equals("cache-control");
    }

    private static void guard(String name) {
        if (isProtocolHeader(name)) {
            throw new IllegalArgumentException("Header '" + name + "' is owned by the protocol and cannot be customized");
        }
    }

    @Override
    public int status() {
        return status;
    }

    @Override
    public TusHeaders headers() {
        return headers.build();
    }

    @Override
    public ResponseCustomizer.Response setHeader(String name, String value) {
        guard(name);
        headers.set(name, value);
        return this;
    }

    @Override
    public ResponseCustomizer.Response addHeader(String name, String value) {
        guard(name);
        headers.add(name, value);
        return this;
    }

    @Override
    public ResponseCustomizer.Response removeHeader(String name) {
        guard(name);
        headers.remove(name);
        return this;
    }

    @Override
    public String body() {
        return body;
    }

    @Override
    public ResponseCustomizer.Response body(String body) {
        this.body = body == null ? "" : body;
        return this;
    }

    TusResponse toResponse(boolean bodyAllowed) {
        return new TusResponse(status, headers.build(), bodyAllowed ? body : "", bodyAllowed ? content : null);
    }
}
