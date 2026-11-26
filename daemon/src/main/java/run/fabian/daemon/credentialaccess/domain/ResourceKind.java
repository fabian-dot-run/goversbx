package run.fabian.daemon.credentialaccess.domain;

/** What a credential's resource is on the provider: GitLab knows projects and groups. */
public enum ResourceKind {
    PROJECT,
    GROUP
}
