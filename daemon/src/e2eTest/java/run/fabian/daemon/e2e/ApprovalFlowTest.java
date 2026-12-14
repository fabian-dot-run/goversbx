package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The whole chain, from inside the sandbox and through its sbx MCP gateway (spec 0006 slice 1, S10):
 * a static sandbox with only the anchor -> goversbx_setup -> the daemon registers it (`sbx mcp add`,
 * `sbx secret set`, `sbx mcp load`) -> the real tools appear in the sandbox's gateway -> a pending
 * request under the REAL sandbox name -> approval -> `sbx policy allow` -> the host is reachable;
 * plus identity isolation, denial, polling, and the tool's own refusals.
 * Methods build on each other, in @Order.
 */
@Order(3)
@ExtendWith(E2eSuite.class)
class ApprovalFlowTest {

    private static final String ISOLATION_HOST = "goversbx-e2e-isolation-check.invalid";   // never contacted; denied
    private static final String POLL_HOST = "goversbx-e2e-poll-check.invalid";             // never contacted; denied

    private static CompletableFuture<ToolResult> secondCall;
    private static JsonNode pendingRequest;

    private final E2eEnvironment env = E2eEnvironment.get();
    private final String target = env.config.targetHost;

    @Test
    @Order(1)
    void targetHostIsBlockedBeforeTheTest() {
        String code = env.a.httpStatus(target);
        assertNotEquals("200", code, target + " is already reachable from " + env.a
                + " - pick a blocked host with GOVERSBX_E2E_TARGET_HOST");
        System.out.println("    " + target + " blocked before the test: HTTP " + code + " - " + env.a.blockedMessage(target));
    }

    @Test
    @Order(2)
    void aSandboxCreatedWithTheAnchorIsStaticAndOffersOnlyTheSetupTool() {
        JsonNode inspected = env.sbx.inspectJson(env.a.name);
        assertEquals("static", inspected.path("mcp_mode").asText(), env.a + " was created with --static-mcp "
                + env.config.anchor + " but sbx inspect does not report static MCP mode: " + inspected);
        assertTrue(env.sbx.mcpServers(env.a.name).contains(env.config.anchor), "the anchor is not attached to " + env.a + ": " + inspected);
        List<String> tools = env.a.toolNames();
        assertTrue(tools.contains("goversbx_setup"), "the anchor's goversbx_setup is not offered by the gateway of " + env.a + ": " + tools);
        // E5: no way for the agent of a static sandbox to attach a registration itself.
        for (String discovery : new String[] {"mcp-find", "mcp-add", "mcp-config-set"}) {
            assertFalse(tools.contains(discovery), "a static sandbox's gateway offers " + discovery + ": " + tools);
        }
        if (tools.contains("request_network_access")) {
            System.out.println("    NOTE: " + env.a + " is registered already (an earlier class did that)");
        }
    }

    @Test
    @Order(3)
    void theSetupToolRegistersThisRunsSandboxesAndTheRealToolsAppear() {
        if (env.a.hasTool("request_network_access")) {
            System.out.println("    NOTE: " + env.a + " was already registered - nothing to set up");
        } else {
            ToolResult setup = env.a.setup();
            assertFalse(setup.isError(), "goversbx_setup failed: " + setup);
            assertTrue(setup.says("Registered"), "goversbx_setup did not register anything: " + setup
                    + "\n" + env.daemon().logTail(30));
            awaitLog("Gateway registration " + E2eConfig.registrationOf(env.a.name) + " attached to sandbox=" + env.a.name, Duration.ofSeconds(30));
            // M2: the tools reach the sandbox's gateway without a restart.
            assertTrue(env.a.awaitTool("request_network_access", Duration.ofSeconds(30)),
                    "request_network_access did not appear in the gateway of " + env.a + " after goversbx_setup");
        }
        // b is only registered along with a if `sbx ls` listed it as running at that moment; sbx stops
        // an idle sandbox (nothing attached, no exec in flight), so b is usually NOT registered here
        // and registers itself through its own goversbx_setup call (identity step below).
        if (env.daemon().logContains("attached to sandbox=" + env.b.name)) {
            System.out.println("    " + env.b + " was running too and got registered in the same round");
        } else {
            System.out.println("    NOTE: " + env.b + " was not running (idle sandboxes stop) and is not registered yet - "
                    + "its own goversbx_setup call will register it");
        }
        List<String> servers = env.sbx.mcpServers(env.a.name);
        assertTrue(servers.contains(E2eConfig.registrationOf(env.a.name)) && servers.contains(env.config.anchor),
                env.a + " should have the anchor and its own registration attached: " + servers);
        assertEquals("static", env.sbx.mcpMode(env.a.name), "loading the registration changed the MCP mode of " + env.a);
        assertTrue(env.sbx.mcpRegistrations().contains(E2eConfig.registrationOf(env.a.name)),
                "sbx mcp ls does not list " + E2eConfig.registrationOf(env.a.name));
        // The token is a host-side secret; the sandbox must not find it anywhere in its environment.
        assertFalse(env.a.sh("env").output().contains("gvsbx-"), "an identity token is visible in the environment of " + env.a);
    }

    @Test
    @Order(4)
    void aCallArrivesAsAPendingRequestUnderTheRealSandboxName() {
        secondCall = env.a.requestAccessAsync(target, 90);
        pendingRequest = env.daemon().awaitPending(target, Duration.ofSeconds(60));
        String name = pendingRequest.path("sandboxName").asText();
        if (name.equals(env.b.name)) {
            throw new AssertionError("the request from " + env.a + " arrived as " + env.b + " - the gateway sent the other "
                    + "sandbox's token; approvals would go to the wrong sandbox");
        }
        assertEquals(env.a.name, name, "pending request carries the wrong sandbox name");
    }

    @Test
    @Order(5)
    void approvalRunsSbxPolicyAllowAndTheToolReportsApproved() throws Exception {
        JsonNode decided = env.daemon().approve(pendingRequest.path("id").asText());
        assertEquals("APPROVED", decided.path("status").asText());
        assertTrue(decided.path("sbxApplied").asBoolean(false), "daemon's sbx policy allow did not apply: " + decided);
        ToolResult second = await(secondCall, Duration.ofSeconds(120));
        assertTrue(second.says("Approved"), "second call did not return Approved: " + second);
        assertTrue(env.daemon().logContains("sbx policy allow network " + target + " --sandbox " + env.a.name + " succeeded"),
                "no successful policy allow in the daemon log:\n" + env.daemon().logTail(30));
    }

    @Test
    @Order(6)
    void approvedHostBecomesReachableFromTheSandbox() {
        assertTrue(env.a.becomesReachable(target, Duration.ofSeconds(30)),
                target + " still not reachable from " + env.a + " after the approval: HTTP " + env.a.httpStatus(target)
                        + " - " + env.a.blockedMessage(target));
        Sbx.Result policy = env.sbx.policyLsJson(env.a.name);
        if (policy.ok() && policy.output().contains(target)) {
            System.out.println("    sbx policy ls " + env.a + " --json lists " + target);
        } else {
            System.out.println("    NOTE: sbx policy ls " + env.a + " --json does not list " + target
                    + " (the reachability check above is the proof)");
        }
    }

    @Test
    @Order(7)
    void approvalIsScopedToTheRequestingSandbox() {
        assertNotEquals("200", env.b.httpStatus(target), target + " became reachable from " + env.b
                + " too - the policy rule was not sandbox-scoped");
    }

    @Test
    @Order(8)
    void identitiesStayPerSandbox() {
        // b registers itself the way an agent would: it sees goversbx_setup only, and calls it.
        env.b.ensureServed();
        ToolResult result = env.b.requestAccess(ISOLATION_HOST, 1);
        assertTrue(result.says("Still pending"), "request from " + env.b + " did not become pending: " + result);
        JsonNode pending = env.daemon().awaitPending(ISOLATION_HOST, Duration.ofSeconds(20));
        assertEquals(env.b.name, pending.path("sandboxName").asText(),
                "request from " + env.b + " arrived under another name - the registrations do not resolve per sandbox");
        env.deny(pending.path("id").asText());
        List<String> servers = env.sbx.mcpServers(env.b.name);
        assertTrue(servers.contains(E2eConfig.registrationOf(env.b.name)) && !servers.contains(E2eConfig.registrationOf(env.a.name)),
                env.b + " must have its own registration and not the one of " + env.a + ": " + servers);
    }

    @Test
    @Order(9)
    void denialLeavesTheHostBlocked() throws Exception {
        String denyHost = env.config.denyHost;
        assertNotEquals("200", env.a.httpStatus(denyHost), denyHost + " is already reachable - pick a blocked host with GOVERSBX_E2E_DENY_HOST");
        CompletableFuture<ToolResult> call = env.a.requestAccessAsync(denyHost, 60);
        JsonNode pending = env.daemon().awaitPending(denyHost, Duration.ofSeconds(30));
        JsonNode decided = env.daemon().deny(pending.path("id").asText());
        assertEquals("DENIED", decided.path("status").asText());
        ToolResult result = await(call, Duration.ofSeconds(90));
        assertTrue(result.says("Denied"), "tool did not report the denial: " + result);
        assertFalse(env.daemon().logContains("sbx policy allow network " + denyHost), "a denial must not run sbx policy allow");
        assertNotEquals("200", env.a.httpStatus(denyHost), denyHost + " became reachable after a denial");
    }

    @Test
    @Order(10)
    void pendingRequestsCanBePolledWithCheckStatus() {
        ToolResult first = env.a.requestAccess(POLL_HOST, 1);
        assertTrue(first.says("Still pending"), first.toString());
        String requestId = first.requestId();
        ToolResult polled = env.a.checkStatus(requestId);
        assertTrue(polled.says("pending") || polled.says("Pending") || polled.says("PENDING"), "poll before the decision: " + polled);
        env.deny(requestId);
        ToolResult afterwards = env.a.checkStatus(requestId);
        assertTrue(afterwards.says("Denied") || afterwards.says("DENIED") || afterwards.says("denied"), "poll after the denial: " + afterwards);
    }

    @Test
    @Order(11)
    void toolRefusesWildcardsAndTheDaemonsOwnLoopback() {
        ToolResult wildcard = env.a.requestAccess("*.example.org", 1);
        assertTrue(wildcard.isError() || wildcard.says("not") , "wildcard host was not refused: " + wildcard);
        assertTrue(env.daemon().requestsFor("*.example.org").isEmpty(), "a request for a wildcard host was created");
        ToolResult loopback = env.a.requestAccess("localhost", 1);
        assertTrue(loopback.isError() || loopback.says("not allowed"), "bare localhost was not refused: " + loopback);
        assertTrue(env.daemon().requestsFor("localhost").isEmpty(), "a request for the daemon's own loopback was created");
    }

    private void awaitLog(String needle, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!env.daemon().logContains(needle)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("daemon log never contained '" + needle + "':\n" + grep(env.daemon().log(), "sbx"));
            }
            Daemon.sleep(500);
        }
    }

    private static <T> T await(CompletableFuture<T> future, Duration timeout) throws ExecutionException, InterruptedException {
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("the in-sandbox MCP call did not return within " + timeout, e);
        }
    }

    private static String grep(String text, String needle) {
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n")) {
            if (line.contains(needle)) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }
}
