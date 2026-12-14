package com.emtdev.tus.store.azure;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Store-specific part of an upload's state, kept in the {@code .info} blob next to the tus fields.
 *
 * @param runs      the data blob's block list, in order, as runs: every write session stages its
 *                  blocks under one random token, block {@code i} of a run having the id
 *                  {@code base64(token + i)}. One entry per commit instead of one per block keeps
 *                  the state small
 * @param tailSize  bytes in the last block of the list; a small one is merged into the next write
 * @param assembled the data blob is the complete upload, committed with the blob customizer
 */
record AzureState(List<Run> runs, long tailSize, boolean assembled) {

    static final AzureState EMPTY = new AzureState(List.of(), 0, false);
    static final AzureState ASSEMBLED = new AzureState(List.of(), 0, true);

    /** Blocks {@code 0 .. count-1} staged under {@code token} (12 random bytes, base64). */
    record Run(String token, int count) {

        Run {
            if (count < 1) {
                throw new IllegalArgumentException("A run has at least one block");
            }
        }

        void addIds(List<String> ids) {
            byte[] raw = Base64.getDecoder().decode(token);
            for (int i = 0; i < count; i++) {
                ids.add(AzureUploadStore.blockId(raw, i));
            }
        }
    }

    AzureState {
        runs = List.copyOf(runs);
    }

    int blockCount() {
        int count = 0;
        for (Run run : runs) {
            count += run.count();
        }
        return count;
    }

    /** Every block id of the list, in order. */
    List<String> blockIds() {
        List<String> ids = new ArrayList<>(blockCount());
        for (Run run : runs) {
            run.addIds(ids);
        }
        return ids;
    }

    /**
     * The list after a write session: without the last block if the session merged it into its
     * first block, then the session's run.
     */
    AzureState append(Run run, long newTailSize, boolean dropLast) {
        List<Run> next = new ArrayList<>(runs);
        if (dropLast) {
            Run last = next.remove(next.size() - 1);
            if (last.count() > 1) {
                next.add(new Run(last.token(), last.count() - 1));
            }
        }
        next.add(run);
        return new AzureState(next, newTailSize, false);
    }

    Map<String, String> toExtra() {
        Map<String, String> extra = new LinkedHashMap<>();
        if (!runs.isEmpty()) {
            List<String> encoded = new ArrayList<>(runs.size());
            for (Run run : runs) {
                encoded.add(run.token() + ":" + run.count());
            }
            extra.put("azure.runs", String.join(",", encoded));
        }
        extra.put("azure.tail", Long.toString(tailSize));
        extra.put("azure.assembled", Boolean.toString(assembled));
        return extra;
    }

    static AzureState fromExtra(Map<String, String> extra) {
        List<Run> runs = new ArrayList<>();
        String encoded = extra.get("azure.runs");
        if (encoded != null && !encoded.isEmpty()) {
            for (String run : encoded.split(",")) {
                int colon = run.lastIndexOf(':');
                runs.add(new Run(run.substring(0, colon), Integer.parseInt(run.substring(colon + 1))));
            }
        }
        return new AzureState(runs,
                Long.parseLong(extra.getOrDefault("azure.tail", "0")),
                Boolean.parseBoolean(extra.getOrDefault("azure.assembled", "false")));
    }
}
