package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadSpec;

import java.io.IOException;

/**
 * Storage for uploads. The core handles the protocol, locking, limits and checksums; a store only
 * persists bytes and state.
 * <p>
 * A store advertises optional features by also implementing {@link DeferredLengthSupport},
 * {@link TerminationSupport}, {@link ConcatenationSupport} or {@link ExpirationSupport}. The core
 * derives {@code Tus-Extension} from these, minus extensions disabled in configuration.
 * <p>
 * The core calls {@link #openWrite} and the capability mutators only while holding the upload's
 * lock, so implementations need no per-upload synchronization of their own within one process.
 */
public interface UploadStore {

    /** Creates an empty upload (offset 0). Must fail if {@code spec.id()} already exists. */
    UploadInfo create(UploadSpec spec) throws IOException;

    /** Looks an upload up; {@link UploadLookup.Gone} lets the core answer {@code 410}. */
    UploadLookup find(String id) throws IOException;

    /**
     * Opens a write at {@code upload.offset()}. The core verified the offset against a fresh
     * {@link #find} while holding the lock.
     */
    WriteSession openWrite(UploadInfo upload) throws IOException;
}
