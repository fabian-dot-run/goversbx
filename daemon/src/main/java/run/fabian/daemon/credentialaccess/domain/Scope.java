package run.fabian.daemon.credentialaccess.domain;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What one sandbox credential may do: resource -> permission names. Immutable; {@link #plus} and
 * {@link #minus} return new scopes. A resource with no permissions left is dropped.
 */
public record Scope(Map<ResourceRef, Set<String>> entries) {

    public static final Scope EMPTY = new Scope(Map.of());

    public Scope {
        Map<ResourceRef, Set<String>> copy = new LinkedHashMap<>();
        entries.forEach((resource, names) -> {
            if (!names.isEmpty()) {
                copy.put(resource, Set.copyOf(new TreeSet<>(names)));
            }
        });
        entries = java.util.Collections.unmodifiableMap(copy);
    }

    public static Scope of(ResourceRef resource, Collection<String> permissions) {
        return new Scope(Map.of(resource, Set.copyOf(permissions)));
    }

    public Scope plus(ResourceRef resource, Collection<String> permissions) {
        Map<ResourceRef, Set<String>> next = new LinkedHashMap<>(entries);
        Set<String> merged = new TreeSet<>(next.getOrDefault(resource, Set.of()));
        merged.addAll(permissions);
        next.put(resource, merged);
        return new Scope(next);
    }

    public Scope minus(ResourceRef resource, Collection<String> permissions) {
        if (!entries.containsKey(resource)) {
            return this;
        }
        Map<ResourceRef, Set<String>> next = new LinkedHashMap<>(entries);
        Set<String> left = new TreeSet<>(next.get(resource));
        left.removeAll(permissions);
        next.put(resource, left);
        return new Scope(next);
    }

    public boolean covers(ResourceRef resource, Collection<String> permissions) {
        return entries.getOrDefault(resource, Set.of()).containsAll(permissions);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }
}
