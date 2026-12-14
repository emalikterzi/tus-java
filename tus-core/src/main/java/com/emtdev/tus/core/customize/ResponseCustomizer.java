package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.http.TusHeaders;

/**
 * Last step before a response leaves the core; runs for every response, errors included. Use it
 * for CORS, security headers or error bodies.
 * <p>
 * Guardrail: headers the protocol owns cannot be set or removed here, so a customizer cannot
 * break spec compliance. These are {@code Tus-*}, {@code Upload-*}, {@code Location} and
 * {@code Cache-Control}. Change their values through the matching customization point instead
 * ({@link UploadUrlResolver} for {@code Location}, {@link ExpirationPolicy} for
 * {@code Upload-Expires}, and so on).
 */
@FunctionalInterface
public interface ResponseCustomizer {

    void customize(TusRequestContext context, Response response);

    /** Mutable view of the outgoing response. */
    interface Response {

        int status();

        TusHeaders headers();

        /** @throws IllegalArgumentException for a protocol-owned header */
        Response setHeader(String name, String value);

        /** @throws IllegalArgumentException for a protocol-owned header */
        Response addHeader(String name, String value);

        /** @throws IllegalArgumentException for a protocol-owned header */
        Response removeHeader(String name);

        String body();

        /** Ignored for {@code HEAD} and {@code 204} responses, which have no body. */
        Response body(String body);
    }
}
