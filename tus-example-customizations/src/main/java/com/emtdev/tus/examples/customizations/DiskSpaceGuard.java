package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.UploadListener;
import com.emtdev.tus.core.upload.CreationRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@link UploadListener} refusing new uploads while the upload volume is nearly full. It throws
 * {@link StorageFullException}, which {@link StorageFullMapper} turns into a response: listeners
 * and stores can throw their own exceptions and leave the answer to an {@code ExceptionMapper}.
 */
public class DiskSpaceGuard implements UploadListener {

    private final Path volume;
    private volatile long minFreeBytes;

    public DiskSpaceGuard(Path volume, long minFreeBytes) {
        this.volume = volume;
        this.minFreeBytes = minFreeBytes;
    }

    /** Changes the threshold at runtime, e.g. from an admin endpoint. */
    public void minFreeBytes(long minFreeBytes) {
        this.minFreeBytes = minFreeBytes;
    }

    @Override
    public CreationRequest beforeCreate(TusRequestContext context, CreationRequest request) {
        try {
            long free = Files.getFileStore(Files.createDirectories(volume)).getUsableSpace();
            if (free < minFreeBytes) {
                throw new StorageFullException(free);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return request;
    }

    /** No room for new uploads. */
    public static final class StorageFullException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public StorageFullException(long free) {
            super("Only " + free + " bytes free on the upload volume");
        }
    }
}
