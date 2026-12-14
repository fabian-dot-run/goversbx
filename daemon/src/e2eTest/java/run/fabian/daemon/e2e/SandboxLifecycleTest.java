package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 0006 slice 1, S11 (epic E10 with the real daemon behind the registrations): a served sandbox
 * stays served across `sbx stop` / start and across a restart of sandboxd - still static, the anchor
 * and its own registration still attached, and the FIRST call afterwards is answered as an ordinary
 * request under its own name, with no "registering it now" round. Then P8 against the real sbx: a
 * registered sandbox that is removed loses its registration and both secret records on the daemon's
 * tick. Last class of the suite on purpose: `sbx daemon restart` stops every sandbox on the machine.
 */
@Order(11)
@ExtendWith(E2eSuite.class)
class SandboxLifecycleTest {

    private static final String STOP_HOST = "goversbx-e2e-stop-start-check.invalid";          // never contacted; denied
    private static final String SANDBOXD_HOST = "goversbx-e2e-sandboxd-restart-check.invalid"; // never contacted; denied

    private final E2eEnvironment env = E2eEnvironment.get();

    @Test
    @Order(1)
    void aStoppedAndStartedSandboxIsServedOnItsFirstCall() {
        env.a.ensureServed();
        Sbx.Result stopped = env.sbx.run(Duration.ofMinutes(3), List.of("stop", env.a.name));
        assertTrue(stopped.ok(), "sbx stop " + env.a + " failed:\n" + stopped.output());
        assertEquals("stopped", env.sbx.sandbox(env.a.name).map(row -> row.path("status").asText()).orElse("<missing>"));

        // `sbx exec` starts the sandbox again - the call below is the first thing that runs in it.
        assertServedOnTheFirstCall(STOP_HOST);
    }

    @Test
    @Order(2)
    void aSandboxdRestartKeepsTheSandboxServed() {
        env.a.ensureServed();
        Sbx.Result restarted = env.sbx.run(Duration.ofMinutes(5), List.of("daemon", "restart"));
        assertTrue(restarted.ok(), "sbx daemon restart failed:\n" + restarted.output());
        assertTrue(env.daemon().isAlive(), "the goversbx daemon died with sandboxd");

        assertServedOnTheFirstCall(SANDBOXD_HOST);
    }

    /** P8 / S6 against the real sbx. */
    @Test
    @Order(3)
    void aRemovedSandboxLosesItsRegistrationAndItsSecrets() {
        String name = env.config.sandboxPrefix + "-gone";
        String registration = E2eConfig.registrationOf(name);
        Sandbox gone = env.createSandbox(name, "claude", env.config.kit(), null);
        try {
            gone.ensureServed();
            assertTrue(env.sbx.mcpRegistrations().contains(registration), "sbx mcp ls does not list " + registration);
            assertTrue(env.sbx.secretLs().contains("mcp:" + registration + ":token"), "the header secret of " + registration + " is not stored");
        } finally {
            env.remove(gone);
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(Daemon.CLEANUP_SECONDS * 6L + 30).toNanos();
        while (env.sbx.mcpRegistrations().contains(registration) && System.nanoTime() < deadline) {
            Daemon.sleep(2000);
        }
        assertFalse(env.sbx.mcpRegistrations().contains(registration), registration + " is still registered "
                + (Daemon.CLEANUP_SECONDS * 6 + 30) + "s after its sandbox was removed (tick: " + Daemon.CLEANUP_SECONDS + "s):\n"
                + env.daemon().logTail(20));
        Daemon.sleep(3000);                                  // the two `secret rm` follow the `mcp rm`
        String secrets = env.sbx.secretLs();
        assertFalse(secrets.contains("mcp:" + registration + ":"), "the header secret or its endpoint record outlived the registration:\n" + secrets);
        assertTrue(env.sbx.mcpRegistrations().contains(E2eConfig.registrationOf(env.a.name)),
                "the cleanup removed the registration of a sandbox that still exists");
    }

    private void assertServedOnTheFirstCall(String host) {
        ToolResult first = env.a.requestAccess(host, 1);
        assertFalse(first.says("registering it now"), env.a + " had to be registered again: " + first);
        assertTrue(first.says("Still pending"), "the first call was not answered as an ordinary request: " + first
                + "\n" + env.daemon().logTail(20));
        JsonNode pending = env.daemon().awaitPending(host, Duration.ofSeconds(20));
        assertEquals(env.a.name, pending.path("sandboxName").asText());
        env.deny(pending.path("id").asText());

        assertEquals("static", env.sbx.mcpMode(env.a.name), env.a + " is no longer in static MCP mode");
        List<String> servers = env.sbx.mcpServers(env.a.name);
        assertTrue(servers.contains(env.config.anchor) && servers.contains(E2eConfig.registrationOf(env.a.name)),
                "the anchor and the sandbox's own registration should both still be attached: " + servers);
    }
}
