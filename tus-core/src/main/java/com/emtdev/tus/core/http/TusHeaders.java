package com.emtdev.tus.core.http;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Immutable, case-insensitive HTTP header multimap.
 * <p>
 * Every customization point receives request headers as a {@code TusHeaders}, so it can read them
 * but never change what the core sees. Header names keep the casing of their first occurrence.
 */
public final class TusHeaders {

    private static final TusHeaders EMPTY = new TusHeaders(newMap());

    private final SortedMap<String, List<String>> values;

    private TusHeaders(SortedMap<String, List<String>> values) {
        this.values = values;
    }

    public static TusHeaders empty() {
        return EMPTY;
    }

    /**
     * Copies the given map. Names that differ only in case are merged, in iteration order.
     */
    public static TusHeaders of(Map<String, ? extends Collection<String>> source) {
        Builder builder = builder();
        source.forEach((name, list) -> list.forEach(value -> builder.add(name, value)));
        return builder.build();
    }

    public static Builder builder() {
        return new Builder(newMap());
    }

    public Builder toBuilder() {
        SortedMap<String, List<String>> copy = newMap();
        values.forEach((name, list) -> copy.put(name, new ArrayList<>(list)));
        return new Builder(copy);
    }

    /** The first value of the header, if present. */
    public Optional<String> first(String name) {
        List<String> list = values.get(name);
        return list == null || list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /** All values of the header in received order; empty if absent. */
    public List<String> all(String name) {
        List<String> list = values.get(name);
        return list == null ? List.of() : list;
    }

    public boolean contains(String name) {
        return values.containsKey(name);
    }

    /** Header names, iterated case-insensitively sorted. */
    public Set<String> names() {
        return Collections.unmodifiableSet(values.keySet());
    }

    public boolean isEmpty() {
        return values.isEmpty();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof TusHeaders other && values.equals(other.values);
    }

    @Override
    public int hashCode() {
        return values.hashCode();
    }

    @Override
    public String toString() {
        return values.toString();
    }

    private static SortedMap<String, List<String>> newMap() {
        return new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    }

    /** Mutable builder; {@link #build()} returns an immutable snapshot. */
    public static final class Builder {

        private final SortedMap<String, List<String>> values;

        private Builder(SortedMap<String, List<String>> values) {
            this.values = values;
        }

        public Builder add(String name, String value) {
            validate(name, value);
            values.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            return this;
        }

        public Builder set(String name, String value) {
            validate(name, value);
            List<String> list = new ArrayList<>(1);
            list.add(value);
            values.remove(name);
            values.put(name, list);
            return this;
        }

        public Builder remove(String name) {
            values.remove(name);
            return this;
        }

        public TusHeaders build() {
            SortedMap<String, List<String>> snapshot = newMap();
            values.forEach((name, list) -> snapshot.put(name, List.copyOf(list)));
            return new TusHeaders(Collections.unmodifiableSortedMap(snapshot));
        }

        private static void validate(String name, String value) {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
            if (name.isEmpty()) {
                throw new IllegalArgumentException("Header name must not be empty");
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\r' || c == '\n' || c == 0) {
                    throw new IllegalArgumentException("Header '" + name + "' contains CR, LF or NUL");
                }
            }
        }
    }
}
