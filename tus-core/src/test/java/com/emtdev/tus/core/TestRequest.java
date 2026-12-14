package com.emtdev.tus.core;

import com.emtdev.tus.core.context.Attributes;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusRequest;
import com.emtdev.tus.core.http.UploadBody;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Fluent {@link TusRequest} for tests. Sends {@code Tus-Resumable: 1.0.0} unless removed. */
public final class TestRequest implements TusRequest {

    private String method;
    private final String uri;
    private final TusHeaders.Builder headers = TusHeaders.builder();
    private final Attributes attributes = new Attributes();
    private UploadBody body = UploadBody.empty();
    private String scheme = "http";

    private TestRequest(String method, String uri) {
        this.method = method;
        this.uri = uri;
        headers.set("Tus-Resumable", "1.0.0");
    }

    public static TestRequest of(String method, String uri) {
        return new TestRequest(method, uri);
    }

    public static TestRequest options(String uri) {
        return new TestRequest("OPTIONS", uri).without("Tus-Resumable");
    }

    public static TestRequest head(String uri) {
        return new TestRequest("HEAD", uri);
    }

    public static TestRequest post(long length) {
        return new TestRequest("POST", "/files").header("Upload-Length", length);
    }

    public static TestRequest patch(String uri, long offset, String data) {
        return new TestRequest("PATCH", uri)
                .header("Upload-Offset", offset)
                .header("Content-Type", "application/offset+octet-stream")
                .body(TestBody.of(data));
    }

    public TestRequest header(String name, String value) {
        headers.set(name, value);
        return this;
    }

    public TestRequest header(String name, long value) {
        return header(name, Long.toString(value));
    }

    public TestRequest addHeader(String name, String value) {
        headers.add(name, value);
        return this;
    }

    /** Replaces the method on the wire, e.g. POST with an override header. */
    public TestRequest withMethod(String method) {
        this.method = method;
        return this;
    }

    /** The connection's scheme, as an adapter terminating TLS would report it. */
    public TestRequest scheme(String scheme) {
        this.scheme = scheme;
        return this;
    }

    @Override
    public String scheme() {
        return scheme;
    }

    public TestRequest without(String name) {
        headers.remove(name);
        return this;
    }

    public TestRequest body(UploadBody body) {
        this.body = body;
        return this;
    }

    /** Body with data and {@code Content-Type: application/offset+octet-stream}. */
    public TestRequest upload(String data) {
        return header("Content-Type", "application/offset+octet-stream").body(TestBody.of(data));
    }

    @Override
    public String method() {
        return method;
    }

    @Override
    public String uri() {
        return uri;
    }

    @Override
    public TusHeaders headers() {
        return headers.build();
    }

    @Override
    public Optional<InetSocketAddress> remoteAddress() {
        return Optional.empty();
    }

    @Override
    public Attributes attributes() {
        return attributes;
    }

    @Override
    public UploadBody body() {
        return body;
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
