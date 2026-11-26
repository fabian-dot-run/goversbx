package run.fabian.daemon.credentialaccess.domain;

import java.util.Set;

/**
 * One entry of a provider's permission catalog (GitLab: GraphQL {@code accessTokenPermissions}).
 * {@code boundaries} are the provider's own values (GitLab: {@code PROJECT}, {@code GROUP},
 * {@code USER}, {@code INSTANCE}, ...).
 */
public record Permission(
        String name,
        String action,
        String resource,
        String resourceName,
        String resourceDescription,
        String category,
        String categoryName,
        String description,
        Set<String> boundaries) {

    public Permission {
        boundaries = Set.copyOf(boundaries);
    }

    /**
     * Whether this permission can be granted on a resource of that kind. On a group, permissions
     * with a {@code PROJECT} boundary are grantable too and then cover the group's projects
     * (measured, slice-1 M4).
     */
    public boolean grantableOn(ResourceKind kind) {
        return switch (kind) {
            case PROJECT -> boundaries.contains("PROJECT");
            case GROUP -> boundaries.contains("GROUP") || boundaries.contains("PROJECT");
        };
    }
}
