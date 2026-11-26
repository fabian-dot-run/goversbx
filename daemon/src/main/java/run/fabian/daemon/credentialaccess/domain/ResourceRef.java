package run.fabian.daemon.credentialaccess.domain;

import java.util.Objects;

/**
 * A provider resource as the provider itself described it ({@code describe}) - never the agent's raw
 * string. Equality is by kind and id: a renamed project stays the same resource.
 */
public record ResourceRef(String path, ResourceKind kind, long id, String webUrl) {

    public ResourceRef {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(kind, "kind");
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ResourceRef other && other.kind == kind && other.id == id;
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, id);
    }
}
