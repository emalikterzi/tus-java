package com.emtdev.tus.core;

import com.emtdev.tus.core.customize.ChecksumAlgorithm;
import com.emtdev.tus.core.http.TusHeaders;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.emtdev.tus.core.HeaderParsing.badRequest;
import static com.emtdev.tus.core.http.TusHeaderNames.UPLOAD_CHECKSUM;

/**
 * Verifies the checksum of one request body (K-01..K-05). Either the algorithm is known up front
 * ({@code Upload-Checksum} header), or the checksum arrives as a trailer ({@code checksum-trailer})
 * and every registered algorithm is computed, because the algorithm is only known at the end.
 */
final class ChecksumVerifier {

    enum Outcome { MATCH, MISMATCH, INVALID, ABSENT }

    private final Map<String, ChecksumAlgorithm.Hasher> hashers;
    private final String algorithm;
    private final byte[] expected;

    private ChecksumVerifier(Map<String, ChecksumAlgorithm.Hasher> hashers, String algorithm, byte[] expected) {
        this.hashers = hashers;
        this.algorithm = algorithm;
        this.expected = expected;
    }

    /**
     * From an {@code Upload-Checksum} header: {@code 400} for an unknown algorithm (K-02) or a
     * malformed value, before any byte is read.
     */
    static ChecksumVerifier forHeader(String header, Map<String, ChecksumAlgorithm> algorithms) {
        Parsed parsed = parse(header, algorithms);
        if (parsed.error() != null) {
            throw badRequest(parsed.error());
        }
        return new ChecksumVerifier(Map.of(parsed.algorithm(), algorithms.get(parsed.algorithm()).newHasher()),
                parsed.algorithm(), parsed.expected());
    }

    /** For a checksum announced as trailer ({@code Trailer: Upload-Checksum}). */
    static ChecksumVerifier forTrailer(Map<String, ChecksumAlgorithm> algorithms) {
        Map<String, ChecksumAlgorithm.Hasher> hashers = new LinkedHashMap<>();
        algorithms.forEach((name, algorithm) -> hashers.put(name, algorithm.newHasher()));
        return new ChecksumVerifier(hashers, null, null);
    }

    /** Whether {@code Trailer} announces {@code Upload-Checksum}. */
    static boolean trailerAnnounced(TusHeaders headers) {
        for (String value : headers.all("Trailer")) {
            for (String name : value.split(",")) {
                if (name.strip().equalsIgnoreCase(UPLOAD_CHECKSUM)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Hashes the remaining bytes without consuming them. */
    void update(ByteBuffer data) {
        for (ChecksumAlgorithm.Hasher hasher : hashers.values()) {
            hasher.update(data.duplicate());
        }
    }

    /** Compares once the whole body was read; trailer mode reads the checksum from the trailers. */
    Outcome verify(TusHeaders trailers, Map<String, ChecksumAlgorithm> algorithms) {
        if (algorithm != null) {
            return MessageDigest.isEqual(expected, hashers.get(algorithm).digest()) ? Outcome.MATCH : Outcome.MISMATCH;
        }
        List<String> values = trailers.all(UPLOAD_CHECKSUM);
        if (values.isEmpty()) {
            return Outcome.ABSENT; // announced but not sent: the client gave no checksum
        }
        if (values.size() > 1) {
            return Outcome.INVALID;
        }
        Parsed parsed = parse(values.get(0).strip(), algorithms);
        if (parsed.error() != null) {
            return Outcome.INVALID;
        }
        return MessageDigest.isEqual(parsed.expected(), hashers.get(parsed.algorithm()).digest())
                ? Outcome.MATCH : Outcome.MISMATCH;
    }

    private record Parsed(String algorithm, byte[] expected, String error) {
    }

    private static Parsed parse(String value, Map<String, ChecksumAlgorithm> algorithms) {
        String[] parts = value.split(" ", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return new Parsed(null, null, "Upload-Checksum must be '<algorithm> <base64 checksum>'");
        }
        if (!algorithms.containsKey(parts[0])) {
            return new Parsed(null, null, "Unsupported checksum algorithm '" + parts[0] + "'; supported: "
                    + String.join(",", algorithms.keySet()));
        }
        try {
            return new Parsed(parts[0], Base64.getDecoder().decode(parts[1]), null);
        } catch (IllegalArgumentException e) {
            return new Parsed(null, null, "Upload-Checksum value is not valid Base64");
        }
    }
}
