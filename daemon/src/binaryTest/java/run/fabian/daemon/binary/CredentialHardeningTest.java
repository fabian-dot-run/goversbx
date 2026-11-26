package run.fabian.daemon.binary;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static run.fabian.daemon.binary.CredentialSupport.HOST;
import static run.fabian.daemon.binary.CredentialSupport.approve;
import static run.fabian.daemon.binary.CredentialSupport.approveOk;
import static run.fabian.daemon.binary.CredentialSupport.awaitPendingCredential;
import static run.fabian.daemon.binary.CredentialSupport.expiresAtBody;
import static run.fabian.daemon.binary.CredentialSupport.request;
import static run.fabian.daemon.binary.CredentialSupport.requestArgs;
import static run.fabian.daemon.binary.DaemonProcess.env;
import static run.fabian.daemon.binary.DaemonProcess.parse;

/**
 * Credential requests: the fixes from the slice-1 security review that only show end to end -
 * where glab runs, which resource paths and reasons reach a human, and that an approval without an
 * expiry never extends rights the sandbox already holds.
 */
class CredentialHardeningTest {

    private static final String SHOP = "acme/shop";

    @Test
    void glabRunsInTheStateDirAndOddPathsOrLongReasonsAreRefusedBeforeGitLab() throws IOException {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        Path stateDir = Files.createTempDirectory("goversbx-state");
        try (FakeGitLab gitlab = FakeGitLab.start().project(SHOP, 42);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, env("GOVERSBX_STATE_DIR", stateDir.toString()))) {
            Mcp sandbox = daemon.asSandbox("cred-hardening");

            for (String path : List.of("acme/../shop", ".", "acme//shop")) {
                JsonNode refused = request(sandbox, path, List.of("read_project"), 5);
                assertTrue(Mcp.isToolError(refused), refused.toString());
                assertTrue(Mcp.text(refused).contains("not a project or group path"), Mcp.text(refused));
            }
            JsonNode longReason = sandbox.callTool("request_credential", Mcp.args("provider", "gitlab",
                    "resource", SHOP, "permissions", List.of("read_project"), "reason", "x".repeat(1001),
                    "timeoutSeconds", 5));
            assertTrue(Mcp.isToolError(longReason), longReason.toString());
            assertTrue(Mcp.text(longReason).contains("longer than 1000 characters"), Mcp.text(longReason));

            assertEquals(0, daemon.adminJson("/api/credential-requests").size());
            assertTrue(gitlab.requests().stream().noneMatch(r -> r.path().startsWith("/api/v4/projects/")
                    || r.path().startsWith("/api/v4/groups/")), gitlab.requests().toString());
            assertFalse(glab.calls().isEmpty(), "glab was asked for the token");
            assertTrue(glab.calls().contains("config get host -g"), glab.calls().toString());
            assertEquals(Set.of(stateDir.toRealPath().toString()), Set.copyOf(glab.workingDirectories()));
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void anApprovalWithoutExpiryThatWouldExtendHeldRightsIsLeftToTheDashboard() throws Exception {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = FakeGitLab.start().project(SHOP, 42);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-default-expiry");
            CompletableFuture<JsonNode> first = sandbox.callToolAsync("request_credential",
                    requestArgs(SHOP, List.of("read_project"), 60));
            Instant held = Instant.now().plus(Duration.ofSeconds(65)).truncatedTo(ChronoUnit.SECONDS);
            approveOk(daemon, awaitPendingCredential(daemon, "cred-default-expiry", first).path("id").asText(),
                    expiresAtBody(held));
            assertTrue(Mcp.text(first.join()).startsWith("Approved - "));

            CompletableFuture<JsonNode> second = sandbox.callToolAsync("request_credential",
                    requestArgs(SHOP, List.of("push_code"), 60));
            String id = awaitPendingCredential(daemon, "cred-default-expiry", second).path("id").asText();
            while (Instant.now().isBefore(held.minus(Duration.ofSeconds(55)))) {
                Thread.sleep(200);
            }

            // What a notification's Approve sends: no expiry.
            HttpResponse<String> notification = approve(daemon, id, "{\"decidedBy\":\"notification\"}");

            assertEquals(409, notification.statusCode(), notification.body());
            JsonNode answer = parse(notification.body());
            assertEquals("decide-in-dashboard", answer.path("code").asText(), notification.body());
            assertTrue(answer.path("error").asText().contains("decide in the dashboard"), notification.body());
            assertEquals(1, gitlab.mints().size(), "nothing minted for the refused default");
            assertEquals(1, daemon.adminJson("/api/credential-requests?status=PENDING").size());

            approveOk(daemon, id, expiresAtBody(Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS)));
            assertTrue(Mcp.text(second.join()).startsWith("Approved - "), "decided in the dashboard instead");
        }
    }
}
