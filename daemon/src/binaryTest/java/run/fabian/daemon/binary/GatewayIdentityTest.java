package run.fabian.daemon.binary;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Epic 0006 slice 1: identity through the sbx MCP gateway. Static sandboxes only (S3), a registration
 * attached to a foreign sandbox is refused and shown (S4), the anchor's setup tool (S5), and the
 * cleanup of removed sandboxes (S6). S1, S2 and S9 are in {@link SandboxIdentityTest}.
 */
class GatewayIdentityTest {

    private static List<String> writes(FakeSbx sbx) {
        return sbx.calls().stream().filter(c -> c.startsWith("mcp") || c.startsWith("secret")).toList();
    }

    private static String requestAccess(Mcp mcp, String host) {
        return Mcp.text(mcp.callTool("request_network_access", Mcp.args("host", host, "reason", "r", "timeoutSeconds", 1)));
    }

    // --- S3 -----------------------------------------------------------------------------------

    @Test
    void aDynamicSandboxIsRefusedWithReasonAndFixAndNothingIsWrittenToSbx() {
        FakeSbx sbx = FakeSbx.create().running("dyn-1").inspect("dyn-1", "dynamic");
        try (DaemonProcess daemon = DaemonProcess.start(sbx)) {
            var response = daemon.postJson(daemon.admin("/api/sandboxes/dyn-1/register"), "");
            assertEquals(200, response.statusCode(), response.body());
            JsonNode result = DaemonProcess.parse(response.body());
            assertFalse(result.path("applied").asBoolean(), response.body());
            String output = result.path("output").asText();
            assertTrue(output.contains("dynamic MCP mode") && output.contains("sbx rm dyn-1") && output.contains("goversbx run"), output);

            // The reactive pass refuses it the same way.
            assertTrue(requestAccess(daemon.mcp(DaemonProcess.PLACEHOLDER).initialize(), "dyn.example").contains("registering it now"));
            daemon.awaitSbxQuiet();
            assertTrue(daemon.requestsFor("dyn.example").isEmpty());

            JsonNode problems = daemon.adminJson("/api/sandboxes/problems");
            assertEquals(1, problems.size(), problems.toString());
            assertEquals("not-served", problems.get(0).path("kind").asText());
            assertEquals("dyn-1", problems.get(0).path("sandbox").asText());
        }
        assertEquals(List.of(), writes(sbx), "no sbx write for a dynamic sandbox");
    }

    @Test
    void aRegisteredSandboxThatTurnedDynamicIsRefused() {
        FakeSbx sbx = FakeSbx.create().running("turn-1");
        try (DaemonProcess daemon = DaemonProcess.start(sbx)) {
            Mcp sandbox = daemon.asSandbox("turn-1");
            assertTrue(requestAccess(sandbox, "turn-a.example").startsWith("Still pending"));

            // E9: its declared set became empty, sbx reports dynamic from then on.
            sbx.inspect("turn-1", "dynamic");
            JsonNode refused = sandbox.callTool("request_network_access", Mcp.args("host", "turn-b.example", "reason", "r", "timeoutSeconds", 1));
            assertTrue(Mcp.isToolError(refused), refused.toString());
            assertTrue(Mcp.text(refused).contains("dynamic MCP mode"), Mcp.text(refused));
            assertTrue(daemon.requestsFor("turn-b.example").isEmpty());
        }
    }

    // --- S4 -----------------------------------------------------------------------------------

    @Test
    void aRegistrationAttachedToAnotherSandboxIsRefusedAndShownInTheDashboard() {
        FakeSbx sbx = FakeSbx.create().running("victim", "thief")
                .inspect("victim", "static", "goversbx", "goversbx-victim");
        try (DaemonProcess daemon = DaemonProcess.start(sbx, DaemonProcess.env("GOVERSBX_IDENTITY_SANDBOX_PATTERN", "victim"))) {
            Mcp victim = daemon.asSandbox("victim");
            assertTrue(requestAccess(victim, "before.example").startsWith("Still pending"));
            assertEquals(0, daemon.adminJson("/api/sandboxes/problems").size());

            // A dynamic sandbox elsewhere on the machine ran `mcp-add goversbx-victim` (epic E3): the
            // gateway now sends the victim's token for the thief's calls too. Whoever calls with it is refused.
            sbx.inspect("thief", "dynamic", "goversbx-victim");
            for (String tool : List.of("request_network_access", "list_credentials", "list_credential_permissions")) {
                Map<String, Object> args = tool.equals("request_network_access")
                        ? Mcp.args("host", "stolen.example", "reason", "r", "timeoutSeconds", 1) : Map.of();
                JsonNode refused = victim.callTool(tool, args);
                assertTrue(Mcp.isToolError(refused), tool + ": " + refused);
                assertTrue(Mcp.text(refused).startsWith("Refused: this sandbox's goversbx registration is attached to another sandbox"),
                        Mcp.text(refused));
                assertFalse(Mcp.text(refused).contains("thief"), "other sandboxes are not named to a sandbox");
            }
            assertTrue(daemon.requestsFor("stolen.example").isEmpty(), "no request is created");

            JsonNode problems = daemon.adminJson("/api/sandboxes/problems");
            assertEquals(1, problems.size(), problems.toString());
            assertEquals("foreign-attachment", problems.get(0).path("kind").asText());
            assertEquals("victim", problems.get(0).path("sandbox").asText());
            assertEquals("thief", problems.get(0).path("holder").asText());
            assertEquals("sbx mcp unload goversbx-victim --sandbox thief", problems.get(0).path("fix").asText());

            // The human detached it: the victim is served again and the dashboard is clean.
            sbx.inspect("thief", "dynamic");
            assertTrue(requestAccess(victim, "after.example").startsWith("Still pending"));
            assertEquals(0, daemon.adminJson("/api/sandboxes/problems").size());
        }
    }

    // --- S5 -----------------------------------------------------------------------------------

    @Test
    void theAnchorOffersOnlyTheSetupToolAndRegistersStaticSandboxes() {
        FakeSbx sbx = FakeSbx.create().running("setup-static", "setup-dynamic").inspect("setup-dynamic", "dynamic");
        try (DaemonProcess daemon = DaemonProcess.start(sbx)) {
            Mcp anchor = new Mcp(daemon.sandboxApi("/mcp/setup"), null).initialize();
            assertEquals("goversbx-setup", anchor.initializeResult.path("serverInfo").path("name").asText());
            List<String> tools = new ArrayList<>();
            anchor.request("tools/list", null).path("result").path("tools").forEach(t -> tools.add(t.path("name").asText()));
            assertEquals(List.of("goversbx_setup"), tools, "one tool, colliding with none of the real ones");

            String answer = Mcp.text(anchor.callTool("goversbx_setup", Map.of()));
            assertTrue(answer.startsWith("Registered 1 sandbox(es) just now. 1 running sandbox(es) cannot be served."), answer);
            assertTrue(answer.contains("dynamic MCP mode") && answer.contains("goversbx run"), answer);
            assertFalse(answer.contains("setup-static") || answer.contains("setup-dynamic"), "counts, no names: " + answer);
            assertNotNull(sbx.tokenFor("setup-static"));
            assertNull(sbx.tokenFor("setup-dynamic"));

            // The registered sandbox's own registration works from here on ...
            assertTrue(requestAccess(daemon.mcp(sbx.tokenFor("setup-static")).initialize(), "setup.example").startsWith("Still pending"));
            assertEquals("setup-static", daemon.awaitPending("setup.example").path("sandboxName").asText());
            // ... and a second call has nothing left to do.
            assertTrue(Mcp.text(anchor.callTool("goversbx_setup", Map.of())).startsWith("No sandbox was waiting for registration."));

            // The real endpoint does not offer the setup tool (the gateway refuses colliding names).
            List<String> real = new ArrayList<>();
            daemon.mcp(null).initialize().request("tools/list", null).path("result").path("tools").forEach(t -> real.add(t.path("name").asText()));
            assertFalse(real.contains("goversbx_setup"), real.toString());
            assertTrue(real.contains("request_network_access"), real.toString());
        }
    }

    @Test
    void theServerToClientStreamSendsItsHeadersAtOnce() throws Exception {
        // The sbx gateway opens this stream right after initialize and waits for the headers; a daemon
        // that sends nothing until the first event makes `sbx create` and `sbx mcp load` hang.
        try (DaemonProcess daemon = DaemonProcess.start(FakeSbx.create())) {
            for (String path : List.of("/mcp", "/mcp/setup")) {
                Mcp session = new Mcp(daemon.sandboxApi(path), null).initialize();
                var request = java.net.http.HttpRequest.newBuilder(daemon.sandboxApi(path))
                        .header("Accept", "text/event-stream").header("Mcp-Session-Id", session.sessionId).GET().build();
                var response = DaemonProcess.HTTP.sendAsync(request, java.net.http.HttpResponse.BodyHandlers.ofInputStream())
                        .get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(200, response.statusCode(), path);
                response.body().close();
            }
        }
    }

    // --- S6 -----------------------------------------------------------------------------------

    @Test
    void aRemovedSandboxLosesItsRegistrationAndBothSecretRecords() {
        FakeSbx sbx = FakeSbx.create().running("clean-gone", "clean-stays");
        try (DaemonProcess daemon = DaemonProcess.start(sbx, DaemonProcess.env("GOVERSBX_IDENTITY_CLEANUP_SECONDS", "1"))) {
            String goneToken = daemon.tokenFor("clean-gone");
            daemon.tokenFor("clean-stays");

            sbx.running("clean-stays");
            awaitCall(sbx, "secret rm mcp:goversbx-clean-gone:token:endpoint --force --no-input");

            assertTrue(sbx.calls().contains("mcp rm --force goversbx-clean-gone --no-input"), sbx.calls().toString());
            assertTrue(sbx.calls().contains("secret rm mcp:goversbx-clean-gone:token --force --no-input"), sbx.calls().toString());
            assertFalse(sbx.calls().stream().anyMatch(c -> (c.startsWith("mcp rm") || c.startsWith("secret rm")) && c.contains("clean-stays")), sbx.calls().toString());
            // Its token is no identity any more.
            assertTrue(requestAccess(daemon.mcp(goneToken).initialize(), "gone.example").contains("registering it now"));
            assertTrue(daemon.requestsFor("gone.example").isEmpty());
        }
    }

    @Test
    void aSandboxCreatedAgainUnderTheNameGetsAFreshToken() {
        FakeSbx sbx = FakeSbx.create().lsJson(row("again", "first"));
        try (DaemonProcess daemon = DaemonProcess.start(sbx, DaemonProcess.env("GOVERSBX_IDENTITY_CLEANUP_SECONDS", "1"))) {
            String first = daemon.tokenFor("again");

            sbx.lsJson(row("again", "second"));
            String second = daemon.tokenFor("again");

            assertNotEquals(first, second);
            assertTrue(requestAccess(daemon.mcp(first).initialize(), "again-old.example").contains("registering it now"));
            assertTrue(requestAccess(daemon.mcp(second).initialize(), "again-new.example").startsWith("Still pending"));
            DaemonProcess.sleep(2500);   // at least two cleanup ticks
            assertFalse(sbx.calls().stream().anyMatch(c -> c.startsWith("mcp rm")),
                    "goversbx-again belongs to the new incarnation: " + sbx.calls());
        }
    }

    @Test
    void cleanupRunsAtStartupOverTheRestoredState() throws Exception {
        FakeSbx sbx = FakeSbx.create().running("startup-gone");
        Map<String, String> sameStateDir = DaemonProcess.env(
                "GOVERSBX_STATE_DIR", java.nio.file.Files.createTempDirectory("goversbx-state-cleanup").toString());
        try (DaemonProcess daemon = DaemonProcess.start(sbx, sameStateDir)) {
            daemon.tokenFor("startup-gone");
        }
        sbx.running();   // removed while the daemon was down
        try (DaemonProcess restarted = DaemonProcess.start(sbx, sameStateDir)) {
            awaitCall(sbx, "mcp rm --force goversbx-startup-gone --no-input");
            assertTrue(restarted.isAlive());
        }
    }

    private static String row(String name, String id) {
        return "[{\"name\":\"" + name + "\",\"id\":\"" + id + "\",\"status\":\"running\",\"agent\":\"claude\"}]";
    }

    private static void awaitCall(FakeSbx sbx, String call) {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            if (sbx.calls().contains(call)) {
                return;
            }
            DaemonProcess.sleep(100);
        }
        throw new AssertionError("sbx was never called with: " + call + "\n" + sbx.calls());
    }
}
