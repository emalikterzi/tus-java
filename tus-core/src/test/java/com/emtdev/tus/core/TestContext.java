package com.emtdev.tus.core;

import com.emtdev.tus.core.context.Attributes;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.http.TusHeaders;

import java.net.InetSocketAddress;
import java.util.Optional;

/** Minimal request context for unit tests. */
public record TestContext(String method, String uri, String scheme, TusHeaders headers, Attributes attributes)
        implements TusRequestContext {

    public static TestContext of(String method, String uri, String... headerPairs) {
        TusHeaders.Builder builder = TusHeaders.builder();
        for (int i = 0; i < headerPairs.length; i += 2) {
            builder.add(headerPairs[i], headerPairs[i + 1]);
        }
        return new TestContext(method, uri, "http", builder.build(), new Attributes());
    }

    /** The same request over TLS. */
    public TestContext https() {
        return new TestContext(method, uri, "https", headers, attributes);
    }

    @Override
    public String originalMethod() {
        return method;
    }

    @Override
    public String path() {
        int q = uri.indexOf('?');
        return q < 0 ? uri : uri.substring(0, q);
    }

    @Override
    public Optional<InetSocketAddress> remoteAddress() {
        return Optional.empty();
    }
}
