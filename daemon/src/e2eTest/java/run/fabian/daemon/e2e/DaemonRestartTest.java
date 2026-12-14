package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Durable registrations against the real gateway (spec 0006 slice 1, S9 and P10 at e2e level): the
 * registration in sbx outlives the daemon, and so must the daemon's knowledge of it - and when that
 * knowledge IS lost, the stale token does not resolve, the daemon registers the sandbox again (a new
 * header secret, the registration loaded again) and the sandbox recovers after a retry, without
 * being restarted (M6).
 *
 * <p>The gateway keeps one MCP session per registration with the daemon. A restarted daemon does not
 * know that session, and until the gateway has connected again (it pings every 10 s) a call can fail
 * once with the gateway's "session not found" - sbx behaviour, accepted in S9. So nothing here
 * asserts on the very first call.
 */
@Order(4)
@ExtendWith(E2eSuite.class)
class DaemonRestartTest {

    private static final String RESTART_HOST = "goversbx-e2e-restart-check.invalid";
    private static final String RECOVERY_HOST = "goversbx-e2e-recovery-check.invalid";

    private final E2eEnvironment env = E2eEnvironment.get();

    @Test
    @Order(1)
    void aRegisteredSandboxIsServedAgainAfterARestartWithoutBeingRegisteredAgain() {
        env.a.ensureServed();
        String attached = "Gateway registration " + E2eConfig.registrationOf(env.a.name) + " attached to sandbox=" + env.a.name;
        int registrationsBefore = countOf(env.daemon().log(), attached);
        Daemon daemon = env.restartDaemon();
        assertTrue(daemon.logContains("sandbox registration(s)"), "restarted daemon did not report loading registrations:\n" + daemon.logTail(20));

        long start = System.nanoTime();
        ToolResult first = env.a.requestAccess(RESTART_HOST, 1);
        ToolResult result = first;
        int calls = 1;
        while (result.isRpcError() && System.nanoTime() - start < Duration.ofSeconds(30).toNanos()) {
            Daemon.sleep(3000);
            result = env.a.requestAccess(RESTART_HOST, 1);
            calls++;
        }
        System.out.println("    first call after the daemon restart: " + first + "\n    served again on call " + calls + ", "
                + Duration.ofNanos(System.nanoTime() - start).toSeconds() + "s after the restart");
        assertFalse(result.says("registering it now"), "a registered sandbox got 'please retry' after a daemon restart: " + result);
        assertTrue(result.says("Still pending"), "not served again within 30s of the daemon restart: " + result + "\n" + daemon.logTail(20));
        JsonNode pending = daemon.awaitPending(RESTART_HOST, Duration.ofSeconds(20));
        assertEquals(env.a.name, pending.path("sandboxName").asText());
        daemon.requestsFor(RESTART_HOST).forEach(r -> {
            if ("PENDING".equals(r.path("status").asText())) {
                env.deny(r.path("id").asText());
            }
        });
        assertEquals(registrationsBefore, countOf(daemon.log(), attached), "the sandbox was registered again after the restart");
    }

    @Test
    @Order(2)
    void aLostRegistrationFileIsRecoveredByReRegisteringLive() {
        Daemon daemon = env.restartDaemonWithoutSavedRegistrations();
        boolean recovered = false;
        try {
            // The gateway first has to notice the new daemon (see the class comment).
            ToolResult first = env.a.requestAccess(RECOVERY_HOST, 1);
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (first.isRpcError() && System.nanoTime() < deadline) {
                Daemon.sleep(3000);
                first = env.a.requestAccess(RECOVERY_HOST, 1);
            }
            assertFalse(first.timedOut(), "P10: the call with the stale token got no answer; the daemon is still waiting for: "
                    + daemon.runningSbxCommands() + "\n" + daemon.logTail(15));
            assertTrue(first.says("registering it now"), "with no saved registrations the stale token must not resolve: " + first);
            ToolResult retry = null;
            for (int attempt = 1; attempt <= 10; attempt++) {
                Daemon.sleep(3000);
                retry = env.a.requestAccess(RECOVERY_HOST, 1);
                if (!retry.says("registering it now") && !retry.isRpcError()) {
                    break;
                }
            }
            assertTrue(retry.says("Still pending"), "sandbox did not recover after re-registration: " + retry
                    + "\n" + daemon.logTail(30));
            JsonNode pending = daemon.awaitPending(RECOVERY_HOST, Duration.ofSeconds(20));
            assertEquals(env.a.name, pending.path("sandboxName").asText(), "re-registered identity resolves to the wrong sandbox");
            env.deny(pending.path("id").asText());
            // The fresh token replaced the header secret in sbx and the repeated load made the gateway
            // connect with it - that is what made the retry work.
            assertTrue(countOf(daemon.log(), "Gateway registration " + E2eConfig.registrationOf(env.a.name) + " attached to sandbox=" + env.a.name) >= 2,
                    "expected a second registration of " + env.a + " in the log:\n" + daemon.logTail(30));
            assertEquals("static", env.sbx.mcpMode(env.a.name), "re-registration changed the MCP mode of " + env.a);
            recovered = true;
        } finally {
            if (!recovered) {
                repairForTheClassesAfterThisOne(daemon);
            }
        }
    }

    /**
     * A failed recovery leaves the daemon without a token for the fixture's sandboxes, and possibly
     * waiting forever for an sbx command. The classes after this one test other things: end what the
     * daemon waits for and register both sandboxes the way the launcher does - outside any tool call.
     */
    private void repairForTheClassesAfterThisOne(Daemon daemon) {
        System.out.println("    repairing the fixture after the failed recovery: killed " + daemon.killRunningSbxCommands());
        Daemon.sleep(2000);
        for (Sandbox sandbox : new Sandbox[] {env.a, env.b}) {
            try {
                System.out.println("    registered " + sandbox + " through the admin endpoint: applied=" + daemon.register(sandbox.name).path("applied"));
            } catch (RuntimeException | AssertionError e) {
                System.out.println("    WARNING: could not register " + sandbox + " again: " + e.getMessage());
            }
        }
    }

    private static int countOf(String text, String needle) {
        int count = 0, from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }
}
