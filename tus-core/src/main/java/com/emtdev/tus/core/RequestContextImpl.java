package com.emtdev.tus.core;

import com.emtdev.tus.core.context.Attributes;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.MethodOverridePolicy;
import com.emtdev.tus.core.http.TusHeaderNames;
import com.emtdev.tus.core.http.TusHeaders;
import com.emtdev.tus.core.http.TusRequest;

import java.net.InetSocketAddress;
import java.util.Locale;
import java.util.Optional;

/** The read-only view handed to customizations; method override is applied here (G-06). */
record RequestContextImpl(String method,
                          String originalMethod,
                          String uri,
                          String path,
                          String scheme,
                          TusHeaders headers,
                          Optional<InetSocketAddress> remoteAddress,
                          Attributes attributes) implements TusRequestContext {

    static RequestContextImpl from(TusRequest request, MethodOverridePolicy overridePolicy) {
        String original = request.method().toUpperCase(Locale.ROOT);
        String effective = request.headers().first(TusHeaderNames.X_HTTP_METHOD_OVERRIDE)
                .map(String::strip)
                .filter(m -> !m.isEmpty())
                .map(m -> m.toUpperCase(Locale.ROOT))
                .flatMap(requested -> overridePolicy.override(original, requested))
                .orElse(original);
        String uri = request.uri();
        int query = uri.indexOf('?');
        String path = query < 0 ? uri : uri.substring(0, query);
        String scheme = "https".equalsIgnoreCase(request.scheme()) ? "https" : "http";
        return new RequestContextImpl(effective, original, uri, path, scheme, request.headers(),
                request.remoteAddress(), request.attributes());
    }
}
