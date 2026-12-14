package com.emtdev.tus.core.spi;

import com.emtdev.tus.core.upload.UploadInfo;
import com.emtdev.tus.core.upload.UploadKind;
import com.emtdev.tus.core.upload.UploadMetadata;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;

/**
 * Text serialization of {@link UploadInfo} for stores that keep state next to the data, e.g. an
 * {@code .info} file or object. Stores may add their own entries; keys starting with
 * {@code tus.} are reserved. The format is {@link Properties}, UTF-8.
 */
public final class UploadInfoCodec {

    private static final String PREFIX = "tus.";

    private UploadInfoCodec() {
    }

    /** Decoded state plus the store's own entries. */
    public record Decoded(UploadInfo upload, Map<String, String> extra) {
    }

    public static byte[] encode(UploadInfo upload, Map<String, String> extra) {
        Properties properties = new Properties();
        extra.forEach((key, value) -> {
            if (key.startsWith(PREFIX)) {
                throw new IllegalArgumentException("Keys starting with '" + PREFIX + "' are reserved: " + key);
            }
            properties.setProperty(key, value);
        });
        properties.setProperty("tus.id", upload.id());
        properties.setProperty("tus.offset", Long.toString(upload.offset()));
        upload.length().ifPresent(length -> properties.setProperty("tus.length", Long.toString(length)));
        if (!upload.metadata().isEmpty()) {
            properties.setProperty("tus.metadata", upload.metadata().headerValue());
        }
        switch (upload.kind()) {
            case UploadKind.Regular regular -> properties.setProperty("tus.kind", "regular");
            case UploadKind.Partial partial -> properties.setProperty("tus.kind", "partial");
            case UploadKind.Final fin -> {
                properties.setProperty("tus.kind", "final");
                properties.setProperty("tus.concat", fin.headerValue());
                properties.setProperty("tus.partials", String.join(" ", fin.partialIds()));
            }
        }
        properties.setProperty("tus.createdAt", upload.createdAt().toString());
        upload.expiresAt().ifPresent(expiry -> properties.setProperty("tus.expiresAt", expiry.toString()));
        StringWriter writer = new StringWriter();
        try {
            properties.store(writer, null);
        } catch (IOException e) {
            throw new IllegalStateException(e); // StringWriter does not fail
        }
        return writer.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static Decoded decode(byte[] bytes) throws IOException {
        Properties properties = new Properties();
        properties.load(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
        try {
            String id = required(properties, "tus.id");
            long offset = Long.parseLong(required(properties, "tus.offset"));
            String lengthValue = properties.getProperty("tus.length");
            OptionalLong length = lengthValue == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(lengthValue));
            String metadataValue = properties.getProperty("tus.metadata");
            UploadMetadata metadata = metadataValue == null ? UploadMetadata.empty() : UploadMetadata.parse(metadataValue);
            UploadKind kind = switch (required(properties, "tus.kind")) {
                case "regular" -> UploadKind.REGULAR;
                case "partial" -> UploadKind.PARTIAL;
                case "final" -> new UploadKind.Final(
                        List.copyOf(Arrays.asList(required(properties, "tus.partials").split(" "))),
                        required(properties, "tus.concat"));
                default -> throw new IOException("Unknown upload kind in state of " + id);
            };
            Instant createdAt = Instant.parse(required(properties, "tus.createdAt"));
            String expiresValue = properties.getProperty("tus.expiresAt");
            Optional<Instant> expiresAt = expiresValue == null ? Optional.empty() : Optional.of(Instant.parse(expiresValue));
            Map<String, String> extra = new LinkedHashMap<>();
            for (String key : properties.stringPropertyNames()) {
                if (!key.startsWith(PREFIX)) {
                    extra.put(key, properties.getProperty(key));
                }
            }
            return new Decoded(new UploadInfo(id, offset, length, metadata, kind, createdAt, expiresAt), extra);
        } catch (RuntimeException e) {
            throw new IOException("Corrupt upload state: " + e.getMessage(), e);
        }
    }

    private static String required(Properties properties, String key) throws IOException {
        String value = properties.getProperty(key);
        if (value == null) {
            throw new IOException("Upload state lacks " + key);
        }
        return value;
    }
}
