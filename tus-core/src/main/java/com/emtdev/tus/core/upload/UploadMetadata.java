package com.emtdev.tus.core.upload;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Parsed {@code Upload-Metadata}. Values are kept Base64-encoded, as received.
 * <p>
 * Instances are immutable; {@link #with} and {@link #without} return copies, so a listener can
 * amend metadata before creation.
 */
public final class UploadMetadata {

    private static final UploadMetadata EMPTY = new UploadMetadata(Map.of(), "");

    /** key -> Base64 value ("" for keys without value), insertion ordered */
    private final Map<String, String> encoded;
    private final String headerValue;

    private UploadMetadata(Map<String, String> encoded, String headerValue) {
        this.encoded = encoded;
        this.headerValue = headerValue;
    }

    public static UploadMetadata empty() {
        return EMPTY;
    }

    /**
     * Parses an {@code Upload-Metadata} header strictly (spec 335-340): comma-separated pairs,
     * key and value separated by one space, key non-empty and free of spaces, commas and control
     * characters, keys unique, value valid Base64 or absent.
     *
     * @throws IllegalArgumentException if the header violates the grammar
     */
    public static UploadMetadata parse(String header) {
        Objects.requireNonNull(header, "header");
        if (header.isBlank()) {
            throw new IllegalArgumentException("Upload-Metadata must contain at least one pair");
        }
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String rawPair : header.split(",", -1)) {
            String pair = rawPair.strip();
            if (pair.isEmpty()) {
                throw new IllegalArgumentException("Upload-Metadata contains an empty pair");
            }
            int space = pair.indexOf(' ');
            String key = space < 0 ? pair : pair.substring(0, space);
            String value = space < 0 ? "" : pair.substring(space + 1);
            validateKey(key);
            if (value.indexOf(' ') >= 0) {
                throw new IllegalArgumentException("Upload-Metadata value for '" + key + "' contains a space");
            }
            decode(key, value);
            if (pairs.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Upload-Metadata key '" + key + "' is not unique");
            }
        }
        return new UploadMetadata(Collections.unmodifiableMap(pairs), header);
    }

    public Set<String> keys() {
        return encoded.keySet();
    }

    public boolean contains(String key) {
        return encoded.containsKey(key);
    }

    public boolean isEmpty() {
        return encoded.isEmpty();
    }

    /** Decoded bytes; empty array for a key without value. */
    public Optional<byte[]> bytes(String key) {
        String value = encoded.get(key);
        return value == null ? Optional.empty() : Optional.of(decode(key, value));
    }

    /** Decoded value as UTF-8. */
    public Optional<String> string(String key) {
        return bytes(key).map(b -> new String(b, StandardCharsets.UTF_8));
    }

    /** Copy with {@code key} set to the UTF-8 bytes of {@code value}. */
    public UploadMetadata with(String key, String value) {
        validateKey(key);
        Map<String, String> copy = new LinkedHashMap<>(encoded);
        copy.put(key, Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return rebuild(copy);
    }

    public UploadMetadata without(String key) {
        if (!encoded.containsKey(key)) {
            return this;
        }
        Map<String, String> copy = new LinkedHashMap<>(encoded);
        copy.remove(key);
        return rebuild(copy);
    }

    /**
     * Header value to echo in {@code HEAD} responses: exactly what the client sent, unless the
     * metadata was changed with {@link #with}/{@link #without}. Empty string if no metadata.
     */
    public String headerValue() {
        return headerValue;
    }

    private static UploadMetadata rebuild(Map<String, String> pairs) {
        if (pairs.isEmpty()) {
            return EMPTY;
        }
        StringJoiner joiner = new StringJoiner(",");
        pairs.forEach((k, v) -> joiner.add(v.isEmpty() ? k : k + " " + v));
        return new UploadMetadata(Collections.unmodifiableMap(pairs), joiner.toString());
    }

    private static void validateKey(String key) {
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Upload-Metadata key must not be empty");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == ' ' || c == ',' || c < 0x21 || c == 0x7f) {
                throw new IllegalArgumentException("Upload-Metadata key '" + key + "' contains an illegal character");
            }
        }
    }

    private static byte[] decode(String key, String value) {
        try {
            return Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Upload-Metadata value for '" + key + "' is not valid Base64", e);
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof UploadMetadata other && encoded.equals(other.encoded);
    }

    @Override
    public int hashCode() {
        return encoded.hashCode();
    }

    @Override
    public String toString() {
        return "UploadMetadata" + encoded.keySet();
    }
}
