package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;

import java.io.IOException;

/** Store capability behind {@code termination}. */
public interface TerminationSupport {

    /**
     * Frees an upload's resources, complete or not. Afterwards {@link UploadStore#find} returns
     * {@link UploadLookup.Gone} (preferred) or {@link UploadLookup.Missing}.
     */
    void terminate(UploadInfo upload) throws IOException;
}
