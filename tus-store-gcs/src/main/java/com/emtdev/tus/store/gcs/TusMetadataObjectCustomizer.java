package com.emtdev.tus.store.gcs;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadMetadata;
import com.google.cloud.storage.BlobInfo;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** See {@link GcsObjectCustomizer#fromTusMetadata()}. */
final class TusMetadataObjectCustomizer implements GcsObjectCustomizer {

    private static final String RESTRICTED_NAME = "[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}"; // RFC 6838 4.2
    private static final String TOKEN = "[A-Za-z0-9!#$%&'*+.^_`|~-]+";                       // RFC 9110 5.6.2
    private static final Pattern MEDIA_TYPE = Pattern.compile(RESTRICTED_NAME + "/" + RESTRICTED_NAME
            + "(\\s*;\\s*" + TOKEN + "=(" + TOKEN + "|\"[\\x20\\x21\\x23-\\x5B\\x5D-\\x7E]*\"))*");

    private final int maxCustomMetadataBytes;

    TusMetadataObjectCustomizer(int maxCustomMetadataBytes) {
        if (maxCustomMetadataBytes < 0 || maxCustomMetadataBytes > MAX_CUSTOM_METADATA_BYTES) {
            throw new IllegalArgumentException("maxCustomMetadataBytes must be between 0 and " + MAX_CUSTOM_METADATA_BYTES);
        }
        this.maxCustomMetadataBytes = maxCustomMetadataBytes;
    }

    @Override
    public void finalObject(UploadInfo upload, BlobInfo.Builder object) {
        contentType(upload.metadata()).ifPresent(object::setContentType);
        Map<String, String> metadata = customMetadata(upload.metadata(), maxCustomMetadataBytes);
        if (!metadata.isEmpty()) {
            object.setMetadata(metadata);
        }
    }

    /** {@code filetype} if it is a well-formed media type. */
    static Optional<String> contentType(UploadMetadata metadata) {
        return metadata.string("filetype").map(String::strip).filter(type -> MEDIA_TYPE.matcher(type).matches());
    }

    /** Sanitized entries, in metadata order, as long as they fit in {@code budget} UTF-8 bytes. */
    static Map<String, String> customMetadata(UploadMetadata metadata, int budget) {
        Map<String, String> result = new LinkedHashMap<>();
        int used = 0;
        for (String rawKey : metadata.keys()) {
            String key = sanitizeKey(rawKey);
            if (result.containsKey(key)) {
                continue; // two keys that differ only in case or invalid characters: the first wins
            }
            String value = sanitizeValue(metadata.string(rawKey).orElse(""));
            int size = key.length() + value.getBytes(StandardCharsets.UTF_8).length; // key is ASCII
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
        value.codePoints().forEach(c -> {
            if (c != '\t' && (c < 0x20 || (c >= 0x7F && c <= 0x9F))) {
                out.append('?'); // C0/C1 controls, DEL: never valid in a header value
            } else {
                out.appendCodePoint(c);
            }
        });
        return out.toString().strip();
    }

    private static boolean isTokenChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }
}
