package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.http.TusResponse;
import com.emtdev.tus.core.upload.UploadInfo;

import java.util.Optional;

/**
 * Request-level gate: authentication, authorization, rate limiting, CORS preflight. Interceptors
 * run in registration order; to reject, throw {@link TusRejectException}.
 */
public interface TusInterceptor {

    /**
     * Before anything is looked up, right after routing. Return a response to answer the request
     * yourself and skip the protocol handling (e.g. a CORS preflight). The core still adds
     * {@code Tus-Resumable} and runs {@link ResponseCustomizer}s on it.
     */
    default Optional<TusResponse> preHandle(TusRequestContext context, TusOperation operation) {
        return Optional.empty();
    }

    /**
     * Before the core reads or changes an existing upload ({@code HEAD}, {@code PATCH},
     * {@code DELETE}) and for each partial named in a final creation. Typical use: check the upload
     * belongs to the caller.
     */
    default void authorize(TusRequestContext context, TusOperation operation, UploadInfo upload) {
    }
}
