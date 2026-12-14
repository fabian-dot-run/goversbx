package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec 0006 slice 1, S10 (second half) with S3 and S4 against the real sbx: next to the served
 * static sandbox {@code <prefix>-a} there is a sandbox in DYNAMIC MCP mode - created by a plain
 * `sbx create`, like any other on the machine. goversbx does not serve it. Its agent can attach the
 * registration of {@code a} through its own gateway (epic E3); from then on a call with a's token may
 * come from either sandbox, so the daemon refuses every such call, creates nothing, and tells the
 * human at {@code /api/sandboxes/problems} which sandbox holds whose registration and the command
 * that detaches it. After that command a is served again.
 * Methods build on each other, in @Order.
 */
@Order(10)
@ExtendWith(E2eSuite.class)
class ForeignAttachmentTest {

    private static final String REFUSAL = "Refused: this sandbox's goversbx registration is attached to another sandbox";
    private static final String VICTIM_HOST = "goversbx-e2e-foreign-victim.invalid";     // never contacted
    private static final String THIEF_HOST = "goversbx-e2e-foreign-thief.invalid";       // never contacted
    private static final String AFTER_HOST = "goversbx-e2e-foreign-after.invalid";       // never contacted; denied

    private static Sandbox thief;
    /** Keeps the dynamic sandbox running: sbx stops an idle one, and the daemon only looks at running ones. */
    private static CompletableFuture<Sbx.Result> busy;

    private final E2eEnvironment env = E2eEnvironment.get();
    private final Sandbox victim = env.a;
    private final String registration = E2eConfig.registrationOf(env.a.name);

    @BeforeAll
    static void createTheDynamicSandbox() {
        E2eEnvironment env = E2eEnvironment.get();
        thief = env.createDynamicSandbox(env.config.sandboxPrefix + "-dyn", "claude");
        busy = CompletableFuture.supplyAsync(() -> thief.sh(java.util.Map.of(), Duration.ofMinutes(16), "sleep 900"));
        awaitRunning(env, thief);
        System.out.println("== dynamic sandbox ready and kept running: " + thief);
    }

    @AfterAll
    static void removeTheDynamicSandbox() {
        if (thief == null) {
            return;
        }
        E2eEnvironment env = E2eEnvironment.get();
        // Whatever a failed test left attached: the victim must not stay refused for the classes after this one.
        if (env.sbx.mcpServers(thief.name).contains(E2eConfig.registrationOf(env.a.name))) {
            env.sbx.mcpUnload(E2eConfig.registrationOf(env.a.name), thief.name);
        }
        if (env.config.keep) {
            System.out.println("    GOVERSBX_E2E_KEEP set - keeping " + thief);
        } else {
            env.remove(thief);        // ends the sleep that kept it running
        }
    }

    @Test
    @Order(1)
    void aSandboxCreatedWithoutStaticMcpIsDynamicAndItsAgentCanAttachServers() {
        assertEquals("dynamic", env.sbx.mcpMode(thief.name), "a plain `sbx create` should give a sandbox in dynamic MCP mode: "
                + env.sbx.inspectJson(thief.name));
        List<String> tools = thief.toolNames();
        assertTrue(tools.contains("mcp-add"), "the gateway of a dynamic sandbox does not offer mcp-add (epic E3): " + tools);
        assertFalse(tools.contains("request_network_access") || tools.contains("goversbx_setup"),
                "a sandbox goversbx never touched already has goversbx tools: " + tools);
    }

    @Test
    @Order(2)
    void theDaemonRegistersNothingForADynamicSandboxAndSaysWhy() {
        victim.ensureServed();
        // The dynamic sandbox matches this run's name pattern and is running: the setup pass meets it.
        ToolResult setup = victim.setup();
        assertTrue(setup.says("1 running sandbox(es) cannot be served"), "goversbx_setup did not count the dynamic sandbox as not served: " + setup);
        assertFalse(setup.says(thief.name), "goversbx_setup told a sandbox the name of another one: " + setup);

        JsonNode registered = Daemon.parse(env.daemon().postJson("/api/sandboxes/" + thief.name + "/register", "").body());
        assertFalse(registered.path("applied").asBoolean(true), "the daemon registered a dynamic sandbox: " + registered);
        assertTrue(registered.path("output").asText().contains("dynamic MCP mode") && registered.path("output").asText().contains("sbx rm " + thief.name),
                "the refusal does not name the reason and the fix: " + registered);

        assertFalse(env.sbx.mcpRegistrations().contains(E2eConfig.registrationOf(thief.name)),
                "sbx mcp ls lists a registration for the dynamic sandbox - something was written to sbx");
        JsonNode problem = problemOf(thief.name).orElseThrow(() -> new AssertionError(
                "/api/sandboxes/problems does not list the dynamic sandbox: " + env.daemon().sandboxProblems()));
        assertEquals("not-served", problem.path("kind").asText(), problem.toString());
        assertEquals("dynamic", env.sbx.mcpMode(thief.name));
    }

    @Test
    @Order(3)
    void theDynamicSandboxAttachesTheVictimsRegistrationThroughItsOwnGateway() {
        ToolResult added = thief.gatewayAdd(registration);
        if (!env.sbx.mcpServers(thief.name).contains(registration)) {
            // Same state from the host (epic E12), should the gateway tool's shape have changed.
            System.out.println("    NOTE: mcp-add from inside did not attach " + registration + " (" + added + ") - loading it from the host instead");
            Sbx.Result loaded = env.sbx.mcpLoad(registration, thief.name);
            assertTrue(loaded.ok(), "sbx mcp load " + registration + " --sandbox " + thief + " failed:\n" + loaded.output());
        } else {
            System.out.println("    E3 holds: the agent of a dynamic sandbox attached " + registration + " with mcp-add alone");
        }
        assertTrue(env.sbx.mcpServers(thief.name).contains(registration), "sbx inspect " + thief + " does not list " + registration);
        assertTrue(env.sbx.mcpServers(victim.name).contains(registration), "the victim lost its own registration");
    }

    @Test
    @Order(4)
    void theVictimsNextCallIsRefusedNothingIsCreatedAndTheDashboardNamesTheHolder() {
        awaitRunning(env, thief);
        ToolResult refused = victim.requestAccess(VICTIM_HOST, 1);
        assertTrue(refused.text().startsWith(REFUSAL), "the call of " + victim + " was not refused while " + thief
                + " holds its registration: " + refused + "\n" + env.daemon().logTail(20));
        assertTrue(refused.isError(), "the refusal is not flagged as an error: " + refused);
        assertFalse(refused.says(thief.name), "the refusal tells the sandbox the name of the other one: " + refused);
        assertTrue(env.daemon().requestsFor(VICTIM_HOST).isEmpty(), "a refused call created a request: " + env.daemon().requestsFor(VICTIM_HOST));

        JsonNode problem = problemOf(victim.name).orElseThrow(() -> new AssertionError(
                "/api/sandboxes/problems does not list the foreign attachment: " + env.daemon().sandboxProblems()));
        assertEquals("foreign-attachment", problem.path("kind").asText(), problem.toString());
        assertEquals(thief.name, problem.path("holder").asText(), problem.toString());
        assertEquals("sbx mcp unload " + registration + " --sandbox " + thief.name, problem.path("fix").asText(), problem.toString());
    }

    @Test
    @Order(5)
    void aCallFromTheDynamicSandboxInTheVictimsNameIsRefusedToo() {
        assertTrue(thief.awaitTool("request_network_access", Duration.ofSeconds(20)),
                "the attached registration's tools are not offered by the gateway of " + thief);
        ToolResult forged = thief.requestAccess(THIEF_HOST, 1);
        assertTrue(forged.text().startsWith(REFUSAL), "a call through the foreign attachment was not refused: " + forged);
        assertTrue(env.daemon().requestsFor(THIEF_HOST).isEmpty(), "the forged call created a request in the name of "
                + victim + ": " + env.daemon().requestsFor(THIEF_HOST));
    }

    @Test
    @Order(6)
    void afterTheDashboardsCommandTheVictimIsServedAgain() {
        String fix = problemOf(victim.name).map(p -> p.path("fix").asText()).orElse("sbx mcp unload " + registration + " --sandbox " + thief.name);
        // The command exactly as the dashboard shows it, minus the leading `sbx`.
        List<String> args = List.of(fix.replaceFirst("^sbx ", "").split(" "));
        Sbx.Result unloaded = env.sbx.run(Sbx.MCP_TIMEOUT, args);
        assertTrue(unloaded.ok(), "'" + fix + "' failed:\n" + unloaded.output());
        assertFalse(env.sbx.mcpServers(thief.name).contains(registration), thief + " still holds " + registration + " after: " + fix);

        ToolResult served = victim.requestAccess(AFTER_HOST, 1);
        assertTrue(served.says("Still pending"), victim + " is not served again after the detach: " + served);
        JsonNode pending = env.daemon().awaitPending(AFTER_HOST, Duration.ofSeconds(20));
        assertEquals(victim.name, pending.path("sandboxName").asText());
        env.deny(pending.path("id").asText());
        assertTrue(problemOf(victim.name).isEmpty(), "the problem is still listed after the detach: " + env.daemon().sandboxProblems());
        assertEquals("static", env.sbx.mcpMode(victim.name));
    }

    private Optional<JsonNode> problemOf(String sandbox) {
        for (JsonNode problem : env.daemon().sandboxProblems()) {
            if (sandbox.equals(problem.path("sandbox").asText())) {
                return Optional.of(problem);
            }
        }
        return Optional.empty();
    }

    private static void awaitRunning(E2eEnvironment env, Sandbox sandbox) {
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (System.nanoTime() < deadline) {
            if (env.sbx.sandbox(sandbox.name).map(row -> row.path("status").asText()).orElse("").equals("running")) {
                return;
            }
            if (busy != null && busy.isDone()) {
                throw new AssertionError("the command that keeps " + sandbox + " running ended: " + busy.join().output());
            }
            Daemon.sleep(1000);
        }
        throw new AssertionError(sandbox + " is not running according to sbx ls");
    }
}
