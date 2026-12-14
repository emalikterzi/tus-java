package com.emtdev.tus.core.customize;

import com.emtdev.tus.core.context.TusRequestContext;

import java.util.Optional;

/**
 * Maps between URLs and upload ids, in both directions. Keeping both directions in one component
 * guarantees that a {@code Location} the server hands out can later be resolved again, including
 * inside {@code Upload-Concat: final;...}.
 */
public interface UploadUrlResolver {

    /** Whether the request targets the upload creation URL (where {@code POST} is accepted). */
    boolean isCreationUrl(TusRequestContext context);

    /**
     * Extracts an upload id.
     *
     * @param context   the current request
     * @param pathOrUrl the request path, or a partial-upload URL from {@code Upload-Concat}
     *                  (absolute or relative)
     * @return the id, or empty if the URL does not point at an upload of this server
     */
    Optional<String> resolveUploadId(TusRequestContext context, String pathOrUrl);

    /**
     * {@code Location} for a new upload, absolute or relative. Read request headers here to build
     * proxy-aware URLs ({@code Forwarded}, {@code X-Forwarded-*}, tenant host).
     */
    String location(TusRequestContext context, String uploadId);
}
