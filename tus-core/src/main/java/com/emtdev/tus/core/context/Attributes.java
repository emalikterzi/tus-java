package com.emtdev.tus.core.context;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-request, typed key/value bag: the only mutable part of a request context.
 * <p>
 * It carries data between customization points without the core knowing about it. For example, an
 * interceptor stores the authenticated principal and the id generator reads it. Adapters also
 * expose framework objects here (the Netty channel, the {@code HttpServletRequest}), so
 * framework-aware customizations can use them while the core stays framework-free.
 */
public final class Attributes {

    private final ConcurrentHashMap<AttributeKey<?>, Object> values = new ConcurrentHashMap<>();

    public <T> Optional<T> get(AttributeKey<T> key) {
        return Optional.ofNullable(key.type().cast(values.get(key)));
    }

    public <T> void put(AttributeKey<T> key, T value) {
        Objects.requireNonNull(value, "value");
        values.put(key, key.type().cast(value));
    }

    public <T> Optional<T> remove(AttributeKey<T> key) {
        return Optional.ofNullable(key.type().cast(values.remove(key)));
    }

    public boolean contains(AttributeKey<?> key) {
        return values.containsKey(key);
    }
}
