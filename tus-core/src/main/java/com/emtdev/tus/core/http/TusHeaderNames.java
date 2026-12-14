package com.emtdev.tus.core.http;

import java.util.List;

/** Header names used by the protocol. */
public final class TusHeaderNames {

    public static final String TUS_RESUMABLE = "Tus-Resumable";
    public static final String TUS_VERSION = "Tus-Version";
    public static final String TUS_EXTENSION = "Tus-Extension";
    public static final String TUS_MAX_SIZE = "Tus-Max-Size";
    public static final String TUS_CHECKSUM_ALGORITHM = "Tus-Checksum-Algorithm";

    public static final String UPLOAD_OFFSET = "Upload-Offset";
    public static final String UPLOAD_LENGTH = "Upload-Length";
    public static final String UPLOAD_DEFER_LENGTH = "Upload-Defer-Length";
    public static final String UPLOAD_METADATA = "Upload-Metadata";
    public static final String UPLOAD_CONCAT = "Upload-Concat";
    public static final String UPLOAD_EXPIRES = "Upload-Expires";
    public static final String UPLOAD_CHECKSUM = "Upload-Checksum";

    public static final String X_HTTP_METHOD_OVERRIDE = "X-HTTP-Method-Override";

    public static final String LOCATION = "Location";
    public static final String CACHE_CONTROL = "Cache-Control";
    public static final String CONTENT_TYPE = "Content-Type";
    public static final String ALLOW = "Allow";

    /** Media type every {@code PATCH} body (and a creation-with-upload body) must use. */
    public static final String OFFSET_OCTET_STREAM = "application/offset+octet-stream";

    /*
     * CORS is configured by the application (Spring CorsRegistry/CorsFilter, Netty CorsHandler),
     * not by this library: origins, credentials and the server's other endpoints are its business.
     * These lists carry the tus-specific part, which is easy to get wrong.
     */

    /**
     * Request headers browser clients send: add them to {@code Access-Control-Allow-Headers}.
     * Includes the common ones tus clients add ({@code Authorization}, {@code X-Request-ID},
     * {@code X-Requested-With}) and {@code Range} for downloads.
     */
    public static final List<String> CORS_ALLOWED_HEADERS = List.of(
            TUS_RESUMABLE, UPLOAD_OFFSET, UPLOAD_LENGTH, UPLOAD_DEFER_LENGTH, UPLOAD_METADATA,
            UPLOAD_CONCAT, UPLOAD_CHECKSUM, X_HTTP_METHOD_OVERRIDE, CONTENT_TYPE,
            "Authorization", "X-Request-ID", "X-Requested-With", "Range");

    /**
     * Response headers clients must read: add them to {@code Access-Control-Expose-Headers}.
     * Without this, browsers hide {@code Location} and {@code Upload-Offset} from JavaScript and
     * uploads fail.
     */
    public static final List<String> CORS_EXPOSED_HEADERS = List.of(
            LOCATION, TUS_RESUMABLE, TUS_VERSION, TUS_EXTENSION, TUS_MAX_SIZE, TUS_CHECKSUM_ALGORITHM,
            UPLOAD_OFFSET, UPLOAD_LENGTH, UPLOAD_DEFER_LENGTH, UPLOAD_METADATA, UPLOAD_CONCAT, UPLOAD_EXPIRES,
            "X-Request-ID", "Content-Range", "Content-Disposition");

    /** Methods for {@code Access-Control-Allow-Methods}. */
    public static final List<String> CORS_ALLOWED_METHODS = List.of("POST", "GET", "HEAD", "PATCH", "DELETE", "OPTIONS");

    private TusHeaderNames() {
    }
}
