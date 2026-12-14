package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;

import java.io.IOException;

/** Store capability behind {@code creation-defer-length}. */
public interface DeferredLengthSupport {

    /**
     * Sets the length of an upload created with {@code Upload-Defer-Length: 1}. Called once; the
     * core has already checked that it is not below the offset and within the size limit.
     */
    UploadInfo declareLength(UploadInfo upload, long length) throws IOException;
}
