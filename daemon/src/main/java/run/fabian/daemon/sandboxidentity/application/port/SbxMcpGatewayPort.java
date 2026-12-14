package run.fabian.daemon.sandboxidentity.application.port;

import java.util.List;
import java.util.Optional;

/**
 * Driven port for a sandbox's own registration in the sbx MCP gateway (epic 0006). The gateway calls
 * the daemon from the host and sends, per registration, a header whose value is a host-side secret:
 * the sandbox's identity token. Which registration is attached to which sandbox is decided here, on
 * the host; nothing a sandbox sends takes part in it.
 */
public interface SbxMcpGatewayPort {

    /** The gateway registration of sandbox {@code sandboxName}: {@code goversbx-<sandbox>}. */
    static String registrationName(String sandboxName) {
        return "goversbx-" + sandboxName;
    }

    /**
     * Registers {@code goversbx-<sandbox>} with the daemon's endpoint and the header template, stores
     * {@code token} as its header secret and loads it into the sandbox - in that order. Repeatable: a
     * second call replaces the secret, and the load makes the sandbox's gateway connect again with
     * the new value (measured on sbx 0.55.0).
     */
    Result attach(String sandboxName, String token);

    /** The sandbox's MCP mode and attached servers; empty when sbx cannot tell (unknown sandbox, sbx failing). */
    Optional<McpState> inspect(String sandboxName);

    /** Removes {@code goversbx-<sandbox>} and both records of its header secret. Best-effort; never throws. */
    void remove(String sandboxName);

    record Result(boolean applied, String output) {
    }

    /** {@code mode} is sbx's {@code mcp_mode} ("static" or "dynamic"); {@code servers} its {@code mcp_servers}. */
    record McpState(String mode, List<String> servers) {

        public McpState {
            servers = List.copyOf(servers);
        }

        public boolean isStatic() {
            return "static".equals(mode);
        }
    }
}
