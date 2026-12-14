package com.emtdev.tus.store.gcs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Store-specific part of an upload's state, kept in the state object next to the tus fields.
 *
 * @param segments  committed chunk objects, in upload order; their sizes add up to the offset. A
 *                  chunk object that exists but is not listed here (a crash between writing it and
 *                  writing the state, an aborted write, a lost compare-and-swap) is an orphan: never
 *                  counted, deleted when the upload completes or is terminated
 * @param assembled the final object exists (complete upload); no segments are listed any more
 */
record GcsState(List<Segment> segments, boolean assembled) {

    static final GcsState EMPTY = new GcsState(List.of(), false);
    static final GcsState ASSEMBLED = new GcsState(List.of(), true);

    static final String SEGMENTS = "gcs.segments";
    static final String ASSEMBLED_KEY = "gcs.assembled";

    /**
     * One committed chunk object.
     *
     * @param suffix     object name below the upload's chunk prefix
     * @param size       bytes
     * @param generation GCS generation the object was written as; compose pins it, so a chunk
     *                   replaced behind the store's back fails the compose instead of joining in
     */
    record Segment(String suffix, long size, long generation) {
    }

    GcsState {
        segments = List.copyOf(segments);
    }

    long bytes() {
        long total = 0;
        for (Segment segment : segments) {
            total += segment.size();
        }
        return total;
    }

    Map<String, String> toExtra() {
        Map<String, String> extra = new LinkedHashMap<>();
        if (!segments.isEmpty()) {
            List<String> encoded = new ArrayList<>(segments.size());
            for (Segment segment : segments) {
                encoded.add(segment.suffix() + ":" + segment.size() + ":" + segment.generation());
            }
            extra.put(SEGMENTS, String.join(",", encoded));
        }
        if (assembled) {
            extra.put(ASSEMBLED_KEY, "true");
        }
        return extra;
    }

    static GcsState fromExtra(Map<String, String> extra) {
        List<Segment> segments = new ArrayList<>();
        String encoded = extra.get(SEGMENTS);
        if (encoded != null && !encoded.isEmpty()) {
            for (String segment : encoded.split(",")) {
                String[] fields = segment.split(":", 3);
                segments.add(new Segment(fields[0], Long.parseLong(fields[1]), Long.parseLong(fields[2])));
            }
        }
        return new GcsState(segments, Boolean.parseBoolean(extra.getOrDefault(ASSEMBLED_KEY, "false")));
    }
}
