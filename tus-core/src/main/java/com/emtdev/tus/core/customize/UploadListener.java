package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.upload.CreationRequest;
import com.emtdev.tus.core.upload.UploadInfo;

/**
 * Lifecycle hooks. Listeners run synchronously in registration order on the request thread, after
 * the request released its upload locks and before its response is sent: a slow listener delays
 * only its own response, so offload long work. Only {@link #beforeCreate} may influence the
 * protocol; for the others, an exception is logged and ignored, because the state change has
 * already happened.
 */
public interface UploadListener {

    /**
     * Before creation. Return the request unchanged, return an amended copy (e.g. normalized
     * metadata), or throw {@link TusRejectException} to refuse (e.g. disallowed file type).
     */
    default CreationRequest beforeCreate(TusRequestContext context, CreationRequest request) {
        return request;
    }

    default void onCreated(TusRequestContext context, UploadInfo upload) {
    }

    /** After each committed write. */
    default void onProgress(TusRequestContext context, UploadInfo upload) {
    }

    /**
     * While a request is writing, every {@code progressInterval} (server builder, default 1 s).
     * Unlike the other events this runs during the write, on the request thread: keep it fast. The
     * transfer can stop the request, e.g. when a quota is exceeded.
     */
    default void onTransfer(TusRequestContext context, UploadTransfer transfer) {
    }

    /**
     * Once all bytes are stored. Not called for partial uploads (spec: partials are not processed
     * on their own); called for finals once concatenation finished.
     */
    default void onCompleted(TusRequestContext context, UploadInfo upload) {
    }

    default void onTerminated(TusRequestContext context, UploadInfo upload) {
    }

    /** Called by the expiration sweep; there is no request. */
    default void onExpired(UploadInfo upload) {
    }
}
