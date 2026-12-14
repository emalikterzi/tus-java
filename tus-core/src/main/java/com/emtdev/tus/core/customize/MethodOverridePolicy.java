package com.emtdev.tus.core.customize;

import java.util.Optional;
import java.util.Set;

/**
 * Decides whether an {@code X-HTTP-Method-Override} header replaces the request's method.
 * <p>
 * The header exists for clients that cannot send PATCH or DELETE (old HTTP stacks, proxies that
 * only pass GET and POST); they send POST with the intended method in the header. Accepting it on
 * any method lets, for example, a HEAD carrying {@code DELETE} terminate an upload and slip past
 * method-based firewall rules, so the default accepts only that one real use. An override the
 * policy refuses is ignored and the request keeps its method, as tusd does.
 */
@FunctionalInterface
public interface MethodOverridePolicy {

    /**
     * @param method    the method on the wire, upper case
     * @param requested the header's value, upper case
     * @return the method to use instead, or empty to keep {@code method}
     */
    Optional<String> override(String method, String requested);

    /** Default: POST may become PATCH or DELETE; nothing else is overridden. */
    static MethodOverridePolicy postToPatchOrDelete() {
        Set<String> allowed = Set.of("PATCH", "DELETE");
        return (method, requested) -> method.equals("POST") && allowed.contains(requested)
                ? Optional.of(requested) : Optional.empty();
    }

    /** Ignores the header entirely. */
    static MethodOverridePolicy disabled() {
        return (method, requested) -> Optional.empty();
    }

    /**
     * The tus 1.0.0 text taken literally: the header always wins, whatever the method. Only for
     * deployments that need it and have no method-based security rules in front.
     */
    static MethodOverridePolicy any() {
        return (method, requested) -> Optional.of(requested);
    }
}
