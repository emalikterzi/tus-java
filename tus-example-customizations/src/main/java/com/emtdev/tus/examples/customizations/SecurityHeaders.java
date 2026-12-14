package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.ResponseCustomizer;

/**
 * {@link ResponseCustomizer}: adds headers to every tus response, errors included. Protocol headers
 * ({@code Tus-*}, {@code Upload-*}, {@code Location}, {@code Cache-Control}) cannot be changed here;
 * the core keeps them consistent.
 */
public class SecurityHeaders implements ResponseCustomizer {

    @Override
    public void customize(TusRequestContext context, Response response) {
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        if (response.status() >= 500) {
            response.body("Upload service error; please retry"); // no internals in 5xx bodies
        }
    }
}
