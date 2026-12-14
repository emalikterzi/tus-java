package com.emtdev.tus.core;

import com.emtdev.tus.core.customize.TusRejectException;
import com.emtdev.tus.core.http.TusHeaderNames;
import com.emtdev.tus.core.http.TusHeaders;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** Strict request header parsing. Every violation is a {@code 400}. */
final class HeaderParsing {

    private HeaderParsing() {
    }

    /** The header's single value, stripped; {@code 400} if it was sent more than once. */
    static Optional<String> single(TusHeaders headers, String name) {
        List<String> values = headers.all(name);
        if (values.isEmpty()) {
            return Optional.empty();
        }
        if (values.size() > 1) {
            throw badRequest("Header " + name + " must not be repeated");
        }
        return Optional.of(values.get(0).strip());
    }

    /**
     * Non-negative integer header (G-05). Absent is empty, which is not the same as 0; signs,
     * fractions, whitespace inside and overflow are rejected.
     */
    static OptionalLong nonNegativeLong(TusHeaders headers, String name) {
        Optional<String> raw = single(headers, name);
        if (raw.isEmpty()) {
            return OptionalLong.empty();
        }
        String value = raw.get();
        int firstSignificant = 0;
        while (firstSignificant < value.length() - 1 && value.charAt(firstSignificant) == '0') {
            firstSignificant++; // leading zeros are valid digits, not overflow
        }
        if (value.isEmpty() || value.length() - firstSignificant > 19) {
            throw badRequest(name + " must be a non-negative integer");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                throw badRequest(name + " must be a non-negative integer");
            }
        }
        try {
            return OptionalLong.of(Long.parseLong(value.substring(firstSignificant)));
        } catch (NumberFormatException e) {
            throw badRequest(name + " is out of range");
        }
    }

    /** Media type comparison: case-insensitive, parameters ignored (G-09). */
    static boolean isOffsetOctetStream(TusHeaders headers) {
        return single(headers, TusHeaderNames.CONTENT_TYPE)
                .map(v -> v.split(";", 2)[0].strip())
                .filter(TusHeaderNames.OFFSET_OCTET_STREAM::equalsIgnoreCase)
                .isPresent();
    }

    static TusRejectException badRequest(String message) {
        return new TusRejectException(400, message);
    }
}
