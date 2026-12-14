package com.emtdev.tus.core.context;

import java.util.Objects;

/**
 * Typed key for {@link Attributes}. Keys compare by identity: declare them as constants.
 *
 * <pre>{@code
 * public static final AttributeKey<Principal> PRINCIPAL = AttributeKey.of("principal", Principal.class);
 * }</pre>
 *
 * @param <T> value type
 */
public final class AttributeKey<T> {

    private final String name;
    private final Class<T> type;

    private AttributeKey(String name, Class<T> type) {
        this.name = Objects.requireNonNull(name, "name");
        this.type = Objects.requireNonNull(type, "type");
    }

    public static <T> AttributeKey<T> of(String name, Class<T> type) {
        return new AttributeKey<>(name, type);
    }

    public String name() {
        return name;
    }

    public Class<T> type() {
        return type;
    }

    @Override
    public String toString() {
        return "AttributeKey[" + name + ": " + type.getName() + "]";
    }
}
