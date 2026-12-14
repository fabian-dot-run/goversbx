package run.fabian.daemon.sandboxidentity.api;

/**
 * What one registration pass over the running sandboxes did: how many were registered just now, how
 * many were registered before, and how many cannot be served (dynamic MCP mode, or sbx failing).
 * Counts only - a sandbox is not told the names of the others on the host.
 */
public record SetupReport(int registeredNow, int alreadyRegistered, int notServed) {
}
