package run.fabian.daemon.binary;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reactive registration: spawning sbx, parsing `sbx ls` JSON, surviving a misbehaving sbx, surviving a restart. */
class SandboxIdentityTest {

    private static String placeholderCall(DaemonProcess daemon) {
        String answer = Mcp.text(daemon.mcp(DaemonProcess.PLACEHOLDER).initialize()
                .callTool("request_network_access", Mcp.args("host", "id.example", "reason", "r", "timeoutSeconds", 1)));
        daemon.awaitSbxQuiet();   // the registration pass runs behind the answer
        return answer;
    }

    @Test
    void registersRunningSandboxesMatchingThePatternWithExactArguments() {
        FakeSbx sbx = FakeSbx.create().lsJson("""
                [{"name":"match-1","id":"i1","status":"running","agent":"claude","workspaces":["/w"],"created_at":"2026-10-14T00:00:00Z"},
                 {"name":"match-2","id":"i2","status":"stopped"},
                 {"name":"other","id":"i3","status":"running"}]""");
        int port;
        try (DaemonProcess daemon = DaemonProcess.start(sbx, DaemonProcess.env("GOVERSBX_IDENTITY_SANDBOX_PATTERN", "match-.*"))) {
            assertTrue(placeholderCall(daemon).contains("registering it now"));
            port = daemon.sandboxPort;
        }
        // S1: add (endpoint on 127.0.0.1, header template), secret (token on stdin only, never in
        // argv, which `ps` shows), load - in that order, and only for the running sandbox that matches.
        // The token is a per-sandbox secret (gvsbx-<random>), never the name - the F1 fix.
        List<String> writes = sbx.calls().stream().filter(c -> c.startsWith("mcp") || c.startsWith("secret")).toList();
        assertEquals(3, writes.size(), writes.toString());
        assertEquals("mcp add goversbx-match-1 --url http://127.0.0.1:" + port + "/mcp --skip-ssrf-check"
                + " --header X-Goversbx-Sandbox-Name: ${token} --no-input", writes.get(0));
        assertTrue(writes.get(1).matches("secret set mcp:goversbx-match-1:token --force --no-input <stdin:gvsbx-[A-Za-z0-9_-]+>"),
                writes.get(1));
        assertEquals("mcp load goversbx-match-1 --sandbox match-1 --no-input", writes.get(2));
        assertTrue(sbx.calls().indexOf("inspect match-1 --format json --no-input") < sbx.calls().indexOf(writes.get(0)),
                "the mode is read before anything is written: " + sbx.calls());
    }

    @Test
    void registersEachSandboxOnlyOnce() {
        FakeSbx sbx = FakeSbx.create().running("once-1", "once-2");
        try (DaemonProcess daemon = DaemonProcess.start(sbx)) {
            placeholderCall(daemon);
            placeholderCall(daemon);
        }
        assertEquals(2, sbx.calls().stream().filter(c -> c.startsWith("secret")).count(), sbx.calls().toString());
        assertEquals(2, sbx.calls().stream().filter(c -> c.startsWith("ls")).count(), sbx.calls().toString());
    }

    @Test
    void lsFormatArgumentsAreConfigurable() {
        FakeSbx sbx = FakeSbx.create().running("fmt-1");
        try (DaemonProcess daemon = DaemonProcess.start(sbx, DaemonProcess.env("GOVERSBX_SBX_LS_FORMAT_ARGS", "--json"))) {
            placeholderCall(daemon);
        }
        assertTrue(sbx.calls().contains("ls --json --no-input"), sbx.calls().toString());
    }

    @Test
    void survivesAFailingLs() {
        FakeSbx sbx = FakeSbx.create().respond("ls", 1, "error: not signed in to Docker");
        try (DaemonProcess daemon = DaemonProcess.start(sbx)) {
            assertTrue(placeholderCall(daemon).contains("registering it now"));
            assertTrue(daemon.isAlive());
            assertTrue(daemon.log().contains("sbx ls failed (exit 1)"), daemon.log());
        }
    }

    @Test
    void survivesMalformedLsOutput() {
        FakeSbx sbx = FakeSbx.create().lsJson("this is not json");
        try (DaemonProcess daemon = DaemonProcess.start(sbx)) {
            assertTrue(placeholderCall(daemon).contains("registering it now"));
            assertEquals(200, daemon.get(daemon.admin("/api/health")).statusCode());
        }
    }

    @Test
    void survivesAFailingSecretSet() {
        FakeSbx sbx = FakeSbx.create().running("fail-1").respond("secret", 1, "error: unknown flag: --target");
        try (DaemonProcess daemon = DaemonProcess.start(sbx)) {
            assertTrue(placeholderCall(daemon).contains("registering it now"));
            assertTrue(daemon.log().contains("sbx secret set failed (exit 1)"), daemon.log());
        }
    }

    @Test
    void missingSbxBinaryIsLoggedNotFatal() {
        FakeSbx sbx = FakeSbx.create();
        try (DaemonProcess daemon = DaemonProcess.start(sbx, DaemonProcess.env("GOVERSBX_SBX_BINARY", "/nonexistent/sbx"))) {
            assertTrue(placeholderCall(daemon).contains("registering it now"));
            assertTrue(daemon.isAlive());
        }
    }

    private static long secretCalls(FakeSbx sbx) {
        return sbx.calls().stream().filter(c -> c.startsWith("secret")).count();
    }

    @Test
    void registrationSurvivesADaemonRestart() throws IOException {
        FakeSbx sbx = FakeSbx.create().running("durable-1");
        Path stateDir = Files.createTempDirectory("goversbx-state-shared");
        Map<String, String> sameStateDir = DaemonProcess.env("GOVERSBX_STATE_DIR", stateDir.toString());

        String token;
        try (DaemonProcess daemon = DaemonProcess.start(sbx, sameStateDir)) {
            assertTrue(placeholderCall(daemon).contains("registering it now"));
            token = sbx.tokenFor("durable-1");
            assertNotNull(token, sbx.calls().toString());
            assertTrue(Files.exists(stateDir.resolve("sandbox-registrations.json")), "state file written");
        }
        assertEquals(1, secretCalls(sbx), sbx.calls().toString());

        try (DaemonProcess restarted = DaemonProcess.start(sbx, sameStateDir)) {
            assertTrue(restarted.log().contains("Restored 1 sandbox registration(s)"), restarted.log());
            // The sbx proxy still substitutes the token minted before the restart; the restarted
            // daemon must resolve it on the first call - no "please retry", no sbx call at all.
            String answer = Mcp.text(restarted.mcp(token).initialize()
                    .callTool("request_network_access", Mcp.args("host", "durable.example", "reason", "r", "timeoutSeconds", 1)));
            assertTrue(answer.startsWith("Still pending"), answer);
            assertEquals("durable-1", restarted.awaitPending("durable.example").path("sandboxName").asText());
            // And the incarnation is still known: another unregistered caller triggers a pass that
            // registers nothing for durable-1 again.
            assertTrue(placeholderCall(restarted).contains("registering it now"));
        }
        assertEquals(1, secretCalls(sbx), sbx.calls().toString());
    }

    @Test
    void aMissingStateFileFallsBackToReRegistration() throws IOException {
        FakeSbx sbx = FakeSbx.create().running("heal-1");
        Path stateDir = Files.createTempDirectory("goversbx-state-lost");
        Map<String, String> sameStateDir = DaemonProcess.env("GOVERSBX_STATE_DIR", stateDir.toString());

        String staleToken;
        try (DaemonProcess daemon = DaemonProcess.start(sbx, sameStateDir)) {
            placeholderCall(daemon);
            staleToken = sbx.tokenFor("heal-1");
        }
        Files.delete(stateDir.resolve("sandbox-registrations.json"));

        try (DaemonProcess restarted = DaemonProcess.start(sbx, sameStateDir)) {
            Mcp stale = restarted.mcp(staleToken).initialize();
            assertTrue(Mcp.text(stale.callTool("request_network_access",
                    Mcp.args("host", "heal.example", "reason", "r", "timeoutSeconds", 1))).contains("registering it now"));
            restarted.awaitSbxQuiet();
            assertEquals(2, secretCalls(sbx), sbx.calls().toString());
            // What the proxy substitutes from now on is the fresh token, and that one works.
            assertTrue(Mcp.text(restarted.mcp(sbx.tokenFor("heal-1")).initialize().callTool("request_network_access",
                    Mcp.args("host", "heal.example", "reason", "r", "timeoutSeconds", 1))).startsWith("Still pending"));
        }
    }
}
