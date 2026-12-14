package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.upload.UploadInfo;

/**
 * A request that is writing into an upload right now, as seen by {@link UploadListener#onTransfer}.
 */
public interface UploadTransfer {

    /** The upload as it was when this request started writing. */
    UploadInfo upload();

    /** Bytes received by this request so far (not necessarily durable yet). */
    long bytesReceived();

    /** {@code upload().offset() + bytesReceived()}. */
    default long offset() {
        return upload().offset() + bytesReceived();
    }

    /**
     * Stops this request: reading ends and the client gets {@code status} (4xx/5xx) and
     * {@code message}. With {@code terminate}, the upload is removed as well (tusd's StopUpload, e.g.
     * for a quota or a virus found while streaming); otherwise what arrived so far is kept.
     */
    void stop(int status, String message, boolean terminate);
}
