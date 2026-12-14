package com.emtdev.tus.core.http;

import com.emtdev.tus.core.context.Attributes;

import java.net.InetSocketAddress;
import java.util.Optional;

/**
 * A request as an adapter hands it to the core. Adapters only translate; they make no protocol
 * decisions (method override, validation and status codes all happen in the core).
 */
public interface TusRequest {

    /** Method as received on the wire. */
    String method();

    /** Request target: path plus optional query, not percent-decoded. */
    String uri();

    TusHeaders headers();

    /**
     * {@code "https"} when the connection to this server is TLS, {@code "http"} otherwise. Adapters
     * that terminate TLS themselves must report it; it is how absolute URLs get the right scheme.
     */
    default String scheme() {
        return "http";
    }

    Optional<InetSocketAddress> remoteAddress();

    /**
     * Attributes for this request. Adapters may pre-populate framework objects here; see
     * {@link Attributes}.
     */
    Attributes attributes();

    /**
     * Request body. Read lazily: the core reads it only after every header check has passed, so an
     * adapter can send {@code 100 Continue} on the first {@link UploadBody#next()}. If the core
     * answers without reading the body completely, the adapter must drain or close the connection.
     */
    UploadBody body();
}
