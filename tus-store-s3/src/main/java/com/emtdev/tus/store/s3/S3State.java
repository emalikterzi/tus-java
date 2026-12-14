package com.emtdev.tus.store.s3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Store-specific part of an upload's state, kept in the {@code .info} object next to the tus fields.
 *
 * @param multipartId S3 multipart upload id, or {@code null} before the first part
 * @param parts       committed parts, in order
 * @param tailSeq     sequence number of the tail object; a new random key per commit, so neither a
 *                    crash between writing the tail and writing the state nor a concurrent writer
 *                    ever overwrites the committed tail
 * @param tailSize    bytes in the tail object; 0 for none
 * @param assembled   the final object exists (complete upload)
 * @param completing  every part is uploaded and listed, and the multipart upload is being completed;
 *                    a crash in that window leaves this flag, and the next lookup finishes the job
 */
record S3State(String multipartId, List<Part> parts, long tailSeq, long tailSize, boolean assembled, boolean completing) {

    static final S3State EMPTY = new S3State(null, List.of(), 0, 0, false, false);
    static final S3State ASSEMBLED = new S3State(null, List.of(), 0, 0, true, false);

    record Part(int number, long size, String etag) {
    }

    S3State {
        parts = List.copyOf(parts);
    }

    Map<String, String> toExtra() {
        Map<String, String> extra = new LinkedHashMap<>();
        if (multipartId != null) {
            extra.put("s3.multipartId", multipartId);
        }
        if (!parts.isEmpty()) {
            List<String> encoded = new ArrayList<>();
            for (Part part : parts) {
                encoded.add(part.number() + ":" + part.size() + ":" + part.etag());
            }
            extra.put("s3.parts", String.join(",", encoded));
        }
        extra.put("s3.tailSeq", Long.toString(tailSeq));
        extra.put("s3.tailSize", Long.toString(tailSize));
        extra.put("s3.assembled", Boolean.toString(assembled));
        if (completing) {
            extra.put("s3.completing", "true");
        }
        return extra;
    }

    static S3State fromExtra(Map<String, String> extra) {
        List<Part> parts = new ArrayList<>();
        String encoded = extra.get("s3.parts");
        if (encoded != null && !encoded.isEmpty()) {
            for (String part : encoded.split(",")) {
                String[] fields = part.split(":", 3);
                parts.add(new Part(Integer.parseInt(fields[0]), Long.parseLong(fields[1]), fields[2]));
            }
        }
        return new S3State(extra.get("s3.multipartId"), parts,
                Long.parseLong(extra.getOrDefault("s3.tailSeq", "0")),
                Long.parseLong(extra.getOrDefault("s3.tailSize", "0")),
                Boolean.parseBoolean(extra.getOrDefault("s3.assembled", "false")),
                Boolean.parseBoolean(extra.getOrDefault("s3.completing", "false")));
    }
}
