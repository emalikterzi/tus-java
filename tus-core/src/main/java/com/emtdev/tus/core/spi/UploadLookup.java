package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;

import java.util.Objects;

/** Result of {@link UploadStore#find}. */
public sealed interface UploadLookup {

    record Found(UploadInfo upload) implements UploadLookup {
        public Found {
            Objects.requireNonNull(upload, "upload");
        }
    }

    /** Existed once but was terminated or expired, and the store remembers it ({@code 410}). */
    record Gone(String id) implements UploadLookup {
    }

    /** Unknown id ({@code 404}). */
    record Missing(String id) implements UploadLookup {
    }
}
