package com.emtdev.tus.store.s3;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadMetadata;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** See {@link S3ObjectCustomizer#fromTusMetadata()}. */
final class TusMetadataObjectCustomizer implements S3ObjectCustomizer {

    private static final String RESTRICTED_NAME = "[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}"; // RFC 6838 4.2
    private static final String TOKEN = "[A-Za-z0-9!#$%&'*+.^_`|~-]+";                       // RFC 9110 5.6.2
    private static final Pattern MEDIA_TYPE = Pattern.compile(RESTRICTED_NAME + "/" + RESTRICTED_NAME
            + "(\\s*;\\s*" + TOKEN + "=(" + TOKEN + "|\"[\\x20\\x21\\x23-\\x5B\\x5D-\\x7E]*\"))*");

    private final int maxUserMetadataBytes;

    TusMetadataObjectCustomizer(int maxUserMetadataBytes) {
        if (maxUserMetadataBytes < 0 || maxUserMetadataBytes > MAX_USER_METADATA_BYTES) {
            throw new IllegalArgumentException("maxUserMetadataBytes must be between 0 and " + MAX_USER_METADATA_BYTES);
        }
        this.maxUserMetadataBytes = maxUserMetadataBytes;
    }

    @Override
    public void createMultipartUpload(UploadInfo upload, CreateMultipartUploadRequest.Builder request) {
        contentType(upload.metadata()).ifPresent(request::contentType);
        Map<String, String> metadata = userMetadata(upload.metadata(), maxUserMetadataBytes);
        if (!metadata.isEmpty()) {
            request.metadata(metadata);
        }
    }

    @Override
    public void putObject(UploadInfo upload, PutObjectRequest.Builder request) {
        contentType(upload.metadata()).ifPresent(request::contentType);
        Map<String, String> metadata = userMetadata(upload.metadata(), maxUserMetadataBytes);
        if (!metadata.isEmpty()) {
            request.metadata(metadata);
        }
    }

    /** {@code filetype} if it is a well-formed media type. */
    static Optional<String> contentType(UploadMetadata metadata) {
        return metadata.string("filetype").map(String::strip).filter(type -> MEDIA_TYPE.matcher(type).matches());
    }

    /** Sanitized entries, in metadata order, as long as they fit in {@code budget} bytes. */
    static Map<String, String> userMetadata(UploadMetadata metadata, int budget) {
        Map<String, String> result = new LinkedHashMap<>();
        int used = 0;
        for (String rawKey : metadata.keys()) {
            String key = sanitizeKey(rawKey);
            if (result.containsKey(key)) {
                continue; // two keys that differ only in case or invalid characters: the first wins
            }
            String value = sanitizeValue(metadata.string(rawKey).orElse(""));
            int size = key.length() + value.length(); // both ASCII now: chars = UTF-8 bytes
            if (used + size > budget) {
                continue; // drop what does not fit; a later, shorter entry may still fit
            }
            result.put(key, value);
            used += size;
        }
        return result;
    }

    private static String sanitizeKey(String key) {
        StringBuilder out = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            out.append(isTokenChar(c) ? c : '_');
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }

    private static String sanitizeValue(String value) {
        StringBuilder out = new StringBuilder(value.length());
        value.codePoints().forEach(c -> out.append(c == '\t' || (c >= 0x20 && c <= 0x7E) ? (char) c : '?'));
        return out.toString().strip(); // HTTP drops surrounding whitespace anyway
    }

    private static boolean isTokenChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }
}
