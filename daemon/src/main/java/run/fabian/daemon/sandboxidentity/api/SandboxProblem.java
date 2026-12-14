package run.fabian.daemon.sandboxidentity.api;

/**
 * Something the human on the host has to fix before a sandbox is served, for the dashboard.
 * {@code kind} is {@code foreign-attachment} (the registration of {@code sandbox} is attached to
 * {@code holder}) or {@code not-served} (dynamic MCP mode, or the registration failed).
 */
public record SandboxProblem(String kind, String sandbox, String holder, String message, String fix) {
}
