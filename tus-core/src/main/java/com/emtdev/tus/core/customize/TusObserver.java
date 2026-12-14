package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusOperation;
import com.emtdev.tus.core.context.TusRequestContext;

import java.time.Duration;
import java.util.Optional;

/**
 * Sees every finished request: for metrics, access logs or tracing. Runs after the response was
 * built, on the request thread; exceptions are logged and ignored. The request id is in
 * {@code context.attributes().get(TusAttributes.REQUEST_ID)}. Upload lifecycle events (created,
 * completed, terminated, expired) come through {@link UploadListener}.
 */
@FunctionalInterface
public interface TusObserver {

    void requestCompleted(TusRequestContext context, RequestOutcome outcome);

    /**
     * @param operation     what the request did; empty when it was not routed (404, 405)
     * @param status        the response status
     * @param bytesReceived body bytes this request stored or tried to store
     * @param duration      time spent in the core
     */
    record RequestOutcome(Optional<TusOperation> operation, int status, long bytesReceived, Duration duration) {
    }
}
