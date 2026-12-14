package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;

import java.io.IOException;
import java.io.InputStream;

/**
 * Store capability for downloading complete uploads with {@code GET}. Not part of the tus protocol;
 * the server serves downloads only when enabled on its builder.
 */
public interface DownloadSupport {

    /**
     * Opens bytes {@code [from, from + length)} of a complete upload. The caller closes the stream.
     * The core only asks for ranges within the upload's length.
     */
    InputStream openContent(UploadInfo upload, long from, long length) throws IOException;
}
