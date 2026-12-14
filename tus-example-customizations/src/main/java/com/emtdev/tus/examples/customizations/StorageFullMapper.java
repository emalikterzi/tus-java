package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.TusRequestContext;
import com.emtdev.tus.core.customize.ExceptionMapper;
import com.emtdev.tus.core.http.TusResponse;

import java.nio.file.FileSystemException;
import java.util.Optional;

/**
 * {@link ExceptionMapper}: storage full ({@link DiskSpaceGuard.StorageFullException}, or the file
 * system's own "No space left on device") becomes {@code 507 Insufficient Storage} with
 * {@code Retry-After}, instead of a generic {@code 500}. Mappers may only return 4xx/5xx.
 */
public class StorageFullMapper implements ExceptionMapper {

    @Override
    public Optional<TusResponse> map(TusRequestContext context, Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            boolean full = cause instanceof DiskSpaceGuard.StorageFullException
                    || (cause instanceof FileSystemException fs && String.valueOf(fs.getReason()).contains("No space left"));
            if (full) {
                return Optional.of(TusResponse.status(507).header("Retry-After", "600")
                        .body("Upload storage is full").build());
            }
        }
        return Optional.empty(); // the next mapper, or the default 500
    }
}
