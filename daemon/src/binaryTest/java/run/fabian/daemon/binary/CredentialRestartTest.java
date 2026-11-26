package run.fabian.daemon.binary;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static run.fabian.daemon.binary.CredentialSupport.HOST;
import static run.fabian.daemon.binary.CredentialSupport.PLACEHOLDER;
import static run.fabian.daemon.binary.CredentialSupport.approveOk;
import static run.fabian.daemon.binary.CredentialSupport.awaitPendingCredential;
import static run.fabian.daemon.binary.CredentialSupport.expiresAtBody;
import static run.fabian.daemon.binary.CredentialSupport.requestArgs;
import static run.fabian.daemon.binary.DaemonProcess.env;

/** S15: a credential survives a daemon restart and is still expired on time by the per-minute tick. */
class CredentialRestartTest {

    @Test
    @Timeout(value = 200, unit = TimeUnit.SECONDS)   // waits up to two expiry ticks (one per minute)
    void aRestartedDaemonListsTheCredentialAndExpiresItOnTime() throws IOException {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        Path stateDir = Files.createTempDirectory("goversbx-state");
        try (FakeGitLab gitlab = FakeGitLab.start().project("acme/shop", 42)) {
            Instant expiresAt;
            long tokenId;
            try (DaemonProcess first = DaemonProcess.start(sbx, glab, gitlab, env("GOVERSBX_STATE_DIR", stateDir.toString()))) {
                CompletableFuture<JsonNode> call = first.asSandbox("cred-restart").callToolAsync("request_credential",
                        requestArgs("acme/shop", List.of("read_project"), 60));
                expiresAt = Instant.now().plus(Duration.ofSeconds(65)).truncatedTo(ChronoUnit.SECONDS);
                approveOk(first, awaitPendingCredential(first, "cred-restart", call).path("id").asText(), expiresAtBody(expiresAt));
                assertTrue(Mcp.text(call.join()).startsWith("Approved - "));
                tokenId = first.adminJson("/api/credentials").get(0).path("tokenId").asLong();
            }

            try (DaemonProcess second = DaemonProcess.start(sbx, glab, gitlab, env("GOVERSBX_STATE_DIR", stateDir.toString()))) {
                JsonNode listed = second.adminJson("/api/credentials");
                assertEquals(1, listed.size(), listed.toString());
                JsonNode credential = listed.get(0);
                assertEquals("cred-restart", credential.path("sandbox").asText());
                assertEquals(tokenId, credential.path("tokenId").asLong());
                assertEquals(expiresAt, Instant.parse(credential.path("expiresAt").asText()));
                assertEquals("active", credential.path("state").asText(), "restarted before the expiry: " + credential);

                JsonNode expired = awaitState(second, "expired", Duration.ofSeconds(150));
                assertEquals(tokenId, expired.path("tokenId").asLong());
                assertTrue(!Instant.now().isBefore(expiresAt), "expired before " + expiresAt);
                assertTrue(sbx.calls().contains("secret rm --sandbox cred-restart --placeholder " + PLACEHOLDER + " --force --no-input"),
                        sbx.calls().toString());
                assertEquals(List.of(tokenId), gitlab.revoked());
                String listedBySandbox = Mcp.text(second.asSandbox("cred-restart").callTool("list_credentials", Map.of()));
                assertEquals("This sandbox holds no credentials. Request one with request_credential.", listedBySandbox);
            }
        }
    }

    /**
     * Security review finding 8: the previous token's revoke fails at rotation; its id is in
     * credentials.json, and a restarted daemon revokes it at its first tick (right after start).
     */
    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    void aFailedRevokeIsSavedAndRetriedByTheRestartedDaemon() throws IOException {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        Path stateDir = Files.createTempDirectory("goversbx-state");
        Path credentialsFile = stateDir.resolve("credentials.json");
        try (FakeGitLab gitlab = FakeGitLab.start().project("acme/shop", 42).project("acme/docs", 43)) {
            long first;
            long second;
            try (DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, env("GOVERSBX_STATE_DIR", stateDir.toString()))) {
                Mcp sandbox = daemon.asSandbox("cred-pending");
                CompletableFuture<JsonNode> call = sandbox.callToolAsync("request_credential",
                        requestArgs("acme/shop", List.of("read_project"), 60));
                approveOk(daemon, awaitPendingCredential(daemon, "cred-pending", call).path("id").asText(), "{}");
                call.join();
                first = daemon.adminJson("/api/credentials").get(0).path("tokenId").asLong();

                gitlab.failRevokes(true);
                CompletableFuture<JsonNode> rotation = sandbox.callToolAsync("request_credential",
                        requestArgs("acme/docs", List.of("download_code"), 60));
                approveOk(daemon, awaitPendingCredential(daemon, "cred-pending", rotation).path("id").asText(), "{}");
                assertTrue(Mcp.text(rotation.join()).startsWith("Approved - "), "the rotation itself succeeds");
                second = daemon.adminJson("/api/credentials").get(0).path("tokenId").asLong();
                assertFalse(gitlab.requests("DELETE", "/api/v4/personal_access_tokens/" + first).isEmpty(),
                        "the revoke was tried");
                assertEquals(List.of(), gitlab.revoked());
                JsonNode saved = DaemonProcess.parse(Files.readString(credentialsFile));
                assertEquals(List.of(first), saved.path("pendingRevokes").findValues("tokenId").stream()
                        .map(JsonNode::asLong).toList(), "the failed revoke is saved: " + saved);
            }

            gitlab.failRevokes(false);
            try (DaemonProcess restarted = DaemonProcess.start(sbx, glab, gitlab, env("GOVERSBX_STATE_DIR", stateDir.toString()))) {
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (!gitlab.revoked().contains(first) || !pendingRevokes(credentialsFile).isEmpty()) {
                    if (System.nanoTime() > deadline) {
                        fail("token " + first + " not revoked after the restart; revoked " + gitlab.revoked() + ", file "
                                + Files.readString(credentialsFile) + "\nlog:\n" + restarted.log());
                    }
                    DaemonProcess.sleep(200);
                }
                assertEquals(List.of(first), gitlab.revoked(), "only the pending token, not the held one");
                JsonNode credential = restarted.adminJson("/api/credentials").get(0);
                assertEquals(second, credential.path("tokenId").asLong());
                assertEquals("active", credential.path("state").asText());
            }
        }
    }

    private static JsonNode pendingRevokes(Path credentialsFile) throws IOException {
        return DaemonProcess.parse(Files.readString(credentialsFile)).path("pendingRevokes");
    }

    private static JsonNode awaitState(DaemonProcess daemon, String state, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode credential = daemon.adminJson("/api/credentials").get(0);
            if (state.equals(credential.path("state").asText())) {
                return credential;
            }
            DaemonProcess.sleep(500);
        }
        return fail("credential not " + state + " within " + timeout + "; log:\n" + daemon.log());
    }
}
