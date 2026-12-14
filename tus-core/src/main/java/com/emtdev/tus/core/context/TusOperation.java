package com.emtdev.tus.core.context;

/** What a request does, once routing has resolved method and URL. */
public enum TusOperation {
    /** {@code OPTIONS}: server capabilities (also CORS preflight). */
    OPTIONS,
    /** {@code HEAD} on an upload URL: current offset. */
    HEAD,
    /** {@code POST} on the creation URL: new regular, partial or final upload. */
    CREATE,
    /** {@code PATCH} on an upload URL: append data. */
    PATCH,
    /** {@code DELETE} on an upload URL: termination. */
    DELETE,
    /** {@code GET} on an upload URL: download of a complete upload (not part of tus; opt-in). */
    DOWNLOAD
}
