package run.fabian.daemon.credentialaccess.api;

import java.util.List;

public record ScopeEntryView(ResourceView resource, List<String> permissions) {
}
