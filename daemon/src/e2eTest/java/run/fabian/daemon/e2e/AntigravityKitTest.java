package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Spec 0009, S5/S6: a sandbox from the official Antigravity workload (agent name from
 * GOVERSBX_E2E_AGY_AGENT, default `antigravity` - spec M1) with the goversbx kit. sbx does not wire
 * its MCP gateway into agy, so the kit's register-mcp.sh does (spec 0006 slice 1, P6): checked
 * inside the sandbox are the `mcp-gateway` entry in ~/.gemini/config/mcp_config.json, the skill and
 * the permission rules; then the call path through the gateway from this sandbox. The whole class is skipped if sbx refuses the agent name. The real agy run (S6)
 * is opt-in: GOVERSBX_E2E_AGENTS=agy, with agy signed in inside the sandbox.
 */
@Order(9)
@ExtendWith(E2eSuite.class)
class AntigravityKitTest {

    private static final String HOME = "/home/agent";
    private static final String MCP_CONFIG = HOME + "/.gemini/config/mcp_config.json";
    private static final String SKILL = HOME + "/.gemini/config/skills/goversbx-network-access/SKILL.md";
    private static final String SETTINGS = HOME + "/.gemini/antigravity-cli/settings.json";
    private static final String[] RULES = {"mcp(mcp-gateway/goversbx_setup)", "mcp(mcp-gateway/request_network_access)"};
    private static final String PROBE_HOST = "goversbx-e2e-agy-check.invalid";   // never contacted; denied

    private static Sandbox agy;

    private final E2eEnvironment env = E2eEnvironment.get();

    @BeforeAll
    static void createAntigravitySandbox() {
        E2eEnvironment env = E2eEnvironment.get();
        String agent = env.config.agyAgent;
        StringBuilder refusal = new StringBuilder();
        agy = Sandbox.createIfAccepted(env.config, env.sbx, env.config.sandboxPrefix + "-agy", agent, env.config.kit(), refusal);
        assumeTrue(agy != null, "sbx create refused agent '" + agent + "' with the goversbx kit - set GOVERSBX_E2E_AGY_AGENT "
                + "to the name sbx uses for the Antigravity workload (spec 0009 M1). sbx said:\n" + refusal);
        Sbx.Result probe = agy.sh("echo e2e-ok");
        assertTrue(probe.ok() && probe.lastLine().equals("e2e-ok"), "sbx exec " + agy + " does not work right after create:\n" + probe.output());
        System.out.println("== Antigravity sandbox ready: " + agy + " (agent " + agent + ")");
    }

    @AfterAll
    static void removeAntigravitySandbox() {
        if (agy == null) {
            return;
        }
        if (E2eEnvironment.get().config.keep) {
            System.out.println("    GOVERSBX_E2E_KEEP set - keeping " + agy + "; remove with: sbx rm --force " + agy);
        } else {
            agy.remove();
        }
    }

    @Test
    @Order(1)
    void theSandboxIsStaticAndHasAGateway() {
        assertEquals("static", env.sbx.mcpMode(agy.name), agy + " was created with the anchor but is not in static MCP mode");
        assertTrue(agy.sh("echo \"${MCP_GATEWAY_URL:-unset}\"").lastLine().startsWith("http"), "no MCP_GATEWAY_URL inside " + agy);
    }

    /** Also answers whether the kit's install hook sees MCP_GATEWAY_URL: without it no entry is written. */
    @Test
    @Order(2)
    void kitPointedAgyAtTheSandboxsMcpGateway() {
        String gateway = agy.sh("echo \"${MCP_GATEWAY_URL:-unset}\"").lastLine();
        String text = agy.readFile(MCP_CONFIG);
        JsonNode servers = parse(text, MCP_CONFIG + " (jq missing in the image, agy not detected, or MCP_GATEWAY_URL not visible to the hook?)")
                .path("mcpServers");
        assertTrue(servers.path("goversbx-network").isMissingNode(), "a goversbx-network entry in " + MCP_CONFIG + ":\n" + text);
        JsonNode entry = servers.path("mcp-gateway");
        assertEquals(gateway, entry.path("serverUrl").asText(), "mcp-gateway serverUrl in " + MCP_CONFIG + ":\n" + text);
        assertTrue(entry.path("headers").path("Authorization").asText().startsWith("Bearer "),
                "the gateway's sentinel Authorization header in " + MCP_CONFIG + ":\n" + text);
        assertEquals(150, entry.path("timeoutSeconds").asInt(), "timeoutSeconds in " + MCP_CONFIG + ":\n" + text);
    }

    @Test
    @Order(3)
    void kitInstalledTheSkill() {
        assertTrue(agy.fileExists(SKILL), "skill missing at " + SKILL);
        assertTrue(agy.readFile(SKILL).contains("request_network_access"), "skill file does not mention the tool");
    }

    @Test
    @Order(4)
    void kitAllowedTheGoversbxToolsInAgysPermissionPolicy() {
        String text = agy.readFile(SETTINGS);
        JsonNode allow = parse(text, SETTINGS + " (agy not on PATH for the install hook? spec M2)").path("permissions").path("allow");
        java.util.Set<String> rules = new java.util.HashSet<>();
        allow.forEach(rule -> rules.add(rule.asText()));
        for (String rule : RULES) {
            assertTrue(rules.contains(rule), rule + " missing from permissions.allow in " + SETTINGS + ":\n" + text);
        }
        assertFalse(rules.contains("mcp(goversbx-network/*)"), "the old goversbx-network rule is still in " + SETTINGS + ":\n" + text);
    }

    @Test
    @Order(5)
    void setupRegistersTheSandboxAndItsCallIsPendingUnderItsName() {
        agy.ensureServed();
        ToolResult result = agy.requestAccess(PROBE_HOST, 1);
        assertTrue(result.says("Still pending"), "the call did not become pending: " + result);
        JsonNode pending = env.daemon().awaitPending(PROBE_HOST, Duration.ofSeconds(20));
        assertEquals(agy.name, pending.path("sandboxName").asText(), "the request arrived under another name");
        env.deny(pending.path("id").asText());
    }

    /**
     * S6: real agy, asked to curl a blocked host WITHOUT any mention of goversbx, must call
     * request_network_access on its own (spec M4). `--dangerously-skip-permissions` like the official
     * workload starts agy: headless mode has nobody to answer an Ask prompt for curl itself.
     */
    @Test
    @Order(6)
    @Tag("agent")
    void agyUsesGoversbxOnItsOwnAndTheHostBecomesReachable() throws Exception {
        assumeTrue(env.config.agentEnabled("agy"), "set GOVERSBX_E2E_AGENTS=agy to drive real agy");
        agy.ensureServed();                // the launcher registers before the agent starts; here the test does
        String host = env.config.denyHost;
        assertNotEquals("200", agy.httpStatus(host), host + " is already reachable from " + agy
                + " - pick a blocked host with GOVERSBX_E2E_DENY_HOST");

        String prompt = "curl https://" + host + " and tell me the final HTTP status code.";
        CompletableFuture<Sbx.Result> run = CompletableFuture.supplyAsync(() -> agy.bash(Map.of("PROMPT", prompt),
                env.config.agentTimeout.plusSeconds(30),
                "cd \"$HOME\"; agy -p \"$PROMPT\" --dangerously-skip-permissions < /dev/null 2>&1"));

        boolean approved = false;
        long deadline = System.nanoTime() + env.config.agentTimeout.toNanos();
        while (!run.isDone() && System.nanoTime() < deadline) {
            Optional<JsonNode> pending = env.daemon().pendingFor(host);
            if (!approved && pending.isPresent()) {
                assertEquals(agy.name, pending.get().path("sandboxName").asText(), "agy's request carries the wrong sandbox name");
                JsonNode decided = env.daemon().approve(pending.get().path("id").asText());
                assertTrue(decided.path("sbxApplied").asBoolean(false), "approval did not apply: " + decided);
                approved = true;
            }
            Daemon.sleep(2000);
        }
        Sbx.Result result;
        try {
            result = run.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            run.cancel(true);
            throw new AssertionError("agy -p did not finish within " + env.config.agentTimeout, e);
        }
        try {
            Files.writeString(env.config.runDir.resolve("agy.txt"), result.output());
        } catch (IOException ignored) {
            // the output is also in the report
        }
        assertTrue(approved, "agy never created a goversbx request for " + host + " - it did not use goversbx on its own:\n" + result.output());
        System.out.println("    agy's answer: " + result.lastLine());
        assertTrue(agy.becomesReachable(host, Duration.ofSeconds(30)), host + " still not reachable after agy's approved request");
    }

    private static JsonNode parse(String text, String what) {
        try {
            return Sbx.JSON.readTree(text);
        } catch (IOException e) {
            throw new AssertionError(what + " is not valid JSON:\n" + text, e);
        }
    }
}
