package run.fabian.daemon.credentialaccess.api;

import java.util.List;

/** One catalog permission; {@code grantableOn} lists {@code project} and/or {@code group}. */
public record PermissionView(
        String name, String categoryName, String resourceName, String description, List<String> grantableOn) {
}
