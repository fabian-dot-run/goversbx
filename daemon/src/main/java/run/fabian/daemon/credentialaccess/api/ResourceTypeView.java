package run.fabian.daemon.credentialaccess.api;

/** A catalog resource type inside a category (GitLab: Code, Commit, Branch, ...). */
public record ResourceTypeView(String key, String name, String description, int permissionCount) {
}
