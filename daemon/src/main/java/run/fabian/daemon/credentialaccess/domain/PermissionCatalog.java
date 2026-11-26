package run.fabian.daemon.credentialaccess.domain;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** A provider's whole permission catalog; the closed set an agent may request from. */
public record PermissionCatalog(List<Permission> permissions) {

    public PermissionCatalog {
        permissions = List.copyOf(permissions);
    }

    public Optional<Permission> find(String name) {
        return permissions.stream().filter(p -> p.name().equals(name)).findFirst();
    }

    /** Category key -> its permissions, in catalog order. */
    public Map<String, List<Permission>> byCategory() {
        return permissions.stream().collect(Collectors.groupingBy(
                Permission::category, LinkedHashMap::new, Collectors.toList()));
    }
}
