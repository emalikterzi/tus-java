package com.emtdev.tus.core.context;

import com.emtdev.tus.core.http.TusHeaders;

import java.net.InetSocketAddress;
import java.util.Optional;

/**
 * Read-only view of the current request, passed to every customization point.
 * <p>
 * Headers and request line cannot be changed; {@link #attributes()} is the only mutable part. The
 * request body is deliberately absent: only the core consumes it.
 */
public interface TusRequestContext {

    /** Effective method, after an {@code X-HTTP-Method-Override} the policy accepted. Upper case. */
    String method();

    /** Method as it arrived on the wire. */
    String originalMethod();

    /** Request target as received: path plus optional query, e.g. {@code /files/abc?x=1}. */
    String uri();

    /** Path part of {@link #uri()}, without query. Not percent-decoded. */
    String path();

    TusHeaders headers();

    /**
     * {@code "https"} or {@code "http"}: the connection to this server, as the adapter saw it (not
     * proxy-aware; proxies report the client's scheme in {@code Forwarded} / {@code X-Forwarded-Proto}).
     */
    String scheme();

    /** Client address as seen by the adapter (not proxy-aware). */
    Optional<InetSocketAddress> remoteAddress();

    Attributes attributes();
}
