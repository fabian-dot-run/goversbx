package run.fabian.daemon.sandboxidentity.api;

import java.util.Optional;

/**
 * The only thing the {@code mcp} bounded context is allowed to depend on from
 * {@code sandboxidentity}.
 */
public interface SandboxIdentityApi {

    /**
     * Resolves the identity header value to the sandbox incarnation it was minted for (name, and the
     * {@code sbx ls} id when known).
     *
     * <p>The value is a per-sandbox <em>secret token</em> the daemon minted and stored as the header
     * secret of that sandbox's gateway registration; the gateway sends it from the host, a sandbox
     * never sees it and cannot forge it. Returns empty when the value is not a token this daemon
     * currently knows - no header at all (a call that did not come through a registration), a stale
     * token after the daemon's state was lost, or a made-up value. In every empty case the caller
     * must trigger registration and ask for a retry; it must <em>not</em> treat the header value as
     * a sandbox name.
     */
    Optional<SandboxRef> resolveSandbox(String identityHeaderValue);

    /**
     * Why a call resolved to {@code sandbox} must be refused all the same, or empty when it may
     * proceed: the sandbox is (no longer) in static MCP mode, or its registration is attached to
     * another sandbox - which could then act in its name. Checked on every tool call.
     */
    Optional<String> refusalFor(SandboxRef sandbox);

    /** Registers every running sandbox this service doesn't yet know about and can serve. Best-effort; never throws. */
    SetupReport registerAnyUnregisteredSandboxes();

    /**
     * Asks for a registration pass without waiting for it. A tool call that arrived through a
     * sandbox's registration must use this, never the blocking pass: {@code sbx mcp load} of a
     * registration does not return while a call through that registration is in flight (measured on
     * sbx 0.55.0), so registering inside the call would block both.
     */
    default void requestRegistration() {
        registerAnyUnregisteredSandboxes();
    }
}
