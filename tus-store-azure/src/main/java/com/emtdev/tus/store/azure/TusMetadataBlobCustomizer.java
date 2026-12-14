package com.emtdev.tus.store.azure;

import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.options.BlockBlobCommitBlockListOptions;
import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadMetadata;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** See {@link AzureBlobCustomizer#fromTusMetadata()}. */
final class TusMetadataBlobCustomizer implements AzureBlobCustomizer {

    private static final String RESTRICTED_NAME = "[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}"; // RFC 6838 4.2
    private static final String TOKEN = "[A-Za-z0-9!#$%&'*+.^_`|~-]+";                       // RFC 9110 5.6.2
    private static final Pattern MEDIA_TYPE = Pattern.compile(RESTRICTED_NAME + "/" + RESTRICTED_NAME
            + "(\\s*;\\s*" + TOKEN + "=(" + TOKEN + "|\"[\\x20\\x21\\x23-\\x5B\\x5D-\\x7E]*\"))*");

    private final int maxMetadataBytes;

    TusMetadataBlobCustomizer(int maxMetadataBytes) {
        if (maxMetadataBytes < 0 || maxMetadataBytes > MAX_METADATA_BYTES) {
            throw new IllegalArgumentException("maxMetadataBytes must be between 0 and " + MAX_METADATA_BYTES);
        }
        this.maxMetadataBytes = maxMetadataBytes;
    }

    @Override
    public void commitBlockList(UploadInfo upload, BlockBlobCommitBlockListOptions options) {
        contentType(upload.metadata()).ifPresent(type -> {
            BlobHttpHeaders headers = options.getHeaders() != null ? options.getHeaders() : new BlobHttpHeaders();
            options.setHeaders(headers.setContentType(type));
        });
        Map<String, String> existing = options.getMetadata() == null ? Map.of() : options.getMetadata();
        int used = 0;
        for (Map.Entry<String, String> entry : existing.entrySet()) {
            used += entry.getKey().length() + entry.getValue().length();
        }
        Map<String, String> added = blobMetadata(upload.metadata(), maxMetadataBytes - used, existing);
        if (!added.isEmpty()) {
            Map<String, String> merged = new LinkedHashMap<>(existing);
            merged.putAll(added);
            options.setMetadata(merged);
        }
    }

    /** {@code filetype} if it is a well-formed media type. */
    static Optional<String> contentType(UploadMetadata metadata) {
        return metadata.string("filetype").map(String::strip).filter(type -> MEDIA_TYPE.matcher(type).matches());
    }

    static Map<String, String> blobMetadata(UploadMetadata metadata, int budget) {
        return blobMetadata(metadata, budget, Map.of());
    }

    /** Sanitized entries, in metadata order, as long as they fit in {@code budget} bytes. */
    static Map<String, String> blobMetadata(UploadMetadata metadata, int budget, Map<String, String> taken) {
        Map<String, String> result = new LinkedHashMap<>();
        int used = 0;
        for (String rawKey : metadata.keys()) {
            String name = sanitizeName(rawKey);
            if (name.isEmpty() || result.containsKey(name) || containsIgnoreCase(taken, name)) {
                continue; // two keys that differ only in case or invalid characters: the first wins
            }
            String value = sanitizeValue(metadata.string(rawKey).orElse(""));
            if (value.isEmpty()) {
                continue; // Azure does not reliably accept empty metadata values
            }
            int size = name.length() + value.length(); // both ASCII now: chars = bytes
            if (used + size > budget) {
                continue; // drop what does not fit; a later, shorter entry may still fit
            }
            result.put(name, value);
            used += size;
        }
        return result;
    }

    /** A C# identifier: {@code [a-z_][a-z0-9_]*}, lower-cased. */
    static String sanitizeName(String key) {
        StringBuilder out = new StringBuilder(key.length() + 1);
        for (int i = 0; i < key.length(); i++) {
            char c = Character.toLowerCase(key.charAt(i));
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
            out.append(valid ? c : '_');
        }
        if (!out.isEmpty() && Character.isDigit(out.charAt(0))) {
            out.insert(0, '_');
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }

    private static String sanitizeValue(String value) {
        StringBuilder out = new StringBuilder(value.length());
        value.codePoints().forEach(c -> out.append(c == '\t' || (c >= 0x20 && c <= 0x7E) ? (char) c : '?'));
        return out.toString().strip(); // HTTP drops surrounding whitespace anyway
    }

    private static boolean containsIgnoreCase(Map<String, String> map, String name) {
        for (String key : map.keySet()) {
            if (key.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }
}
