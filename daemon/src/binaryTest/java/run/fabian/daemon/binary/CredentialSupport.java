package run.fabian.daemon.binary;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

/** Helpers shared by the credential contract tests (epic 0004 slice 1). */
final class CredentialSupport {

    /** The instance host the daemon derives from {@link FakeGitLab#url()}. */
    static final String HOST = "127.0.0.1";
    static final String PLACEHOLDER = "goversbx-gitlab-token-placeholder-v1";
    /** How the tool answers print an expiry. */
    static final DateTimeFormatter EXPIRY = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm'Z'").withZone(ZoneOffset.UTC);

    private CredentialSupport() {
    }

    static Map<String, Object> requestArgs(String resource, List<String> permissions, int timeoutSeconds) {
        return Mcp.args("provider", "gitlab", "resource", resource, "permissions", permissions,
                "reason", "binary test", "timeoutSeconds", timeoutSeconds);
    }

    static JsonNode request(Mcp sandbox, String resource, List<String> permissions, int timeoutSeconds) {
        return sandbox.callTool("request_credential", requestArgs(resource, permissions, timeoutSeconds));
    }

    /** The exact argv (plus recorded stdin) the daemon runs to hand a GitLab token to a sandbox. */
    static String setCustom(String sandbox, String host, String value) {
        return "secret set-custom --sandbox " + sandbox + " --host " + host + " --env GITLAB_TOKEN --placeholder "
                + PLACEHOLDER + " --value-stdin --no-input <stdin:" + value + ">";
    }

    /** sbx calls that touch the GitLab credential secret (not the identity one). */
    static List<String> credentialSecretCalls(FakeSbx sbx) {
        return sbx.calls().stream().filter(c -> c.contains("--placeholder " + PLACEHOLDER + " ")).toList();
    }

    /** Waits for the one pending credential request of this sandbox. */
    static JsonNode awaitPendingCredential(DaemonProcess daemon, String sandbox) {
        return awaitPendingCredential(daemon, sandbox, null);
    }

    /** Same, failing at once with the answer when the blocking request_credential {@code call} ends first. */
    static JsonNode awaitPendingCredential(DaemonProcess daemon, String sandbox, CompletableFuture<JsonNode> call) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            for (JsonNode r : daemon.adminJson("/api/credential-requests?status=PENDING")) {
                if (sandbox.equals(r.path("sandbox").asText())) {
                    return r;
                }
            }
            if (call != null && call.isDone()) {
                return fail("request_credential answered before a human decided: " + call.join());
            }
            DaemonProcess.sleep(50);
        }
        return fail("no pending credential request of " + sandbox + " within 20s; log:\n" + daemon.log());
    }

    static HttpResponse<String> approve(DaemonProcess daemon, String requestId, String body) {
        return daemon.postJson(daemon.admin("/api/credential-requests/" + requestId + "/approve"), body);
    }

    static JsonNode approveOk(DaemonProcess daemon, String requestId, String body) {
        HttpResponse<String> response = approve(daemon, requestId, body);
        if (response.statusCode() != 200) {
            fail("approve -> " + response.statusCode() + ": " + response.body() + "\nlog:\n" + daemon.log());
        }
        return DaemonProcess.parse(response.body());
    }

    static String expiresAtBody(Instant expiresAt) {
        return "{\"expiresAt\":\"" + expiresAt + "\",\"decidedBy\":\"binary-test\"}";
    }

    /** The requestId at the end of a tool answer. */
    static String requestIdOf(String answer) {
        int at = answer.lastIndexOf("requestId");
        if (at < 0) {
            return fail("no requestId in: " + answer);
        }
        String rest = answer.substring(at + "requestId".length()).replaceAll("^[=(\"]+", "");
        return rest.substring(0, 36);
    }

    /** A tiny executable that prints {@code output} - a token command for the dashboard setup. */
    static Path printingScript(String output) {
        try {
            Path dir = Files.createTempDirectory("token-command");
            Path script = dir.resolve("print-token");
            Files.writeString(script, "#!/bin/sh\necho '" + output + "'\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
            return script;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * None of {@code secrets} appears in the daemon log, any of {@code answers} (admin bodies, MCP
     * texts), any sbx or glab argv (the stdin marker cut off), or any file under {@code dirs}.
     */
    static void assertNoSecretAnywhere(DaemonProcess daemon, FakeSbx sbx, FakeGlab glab, List<String> answers,
            List<Path> dirs, String... secrets) {
        String log = daemon.log();
        List<String> argvs = Stream.concat(
                sbx.calls().stream().map(c -> c.contains(" <stdin:") ? c.substring(0, c.indexOf(" <stdin:")) : c),
                glab.calls().stream()).toList();
        for (String secret : secrets) {
            assertFalse(log.contains(secret), "daemon log contains " + secret + ":\n" + log);
            for (String answer : answers) {
                assertFalse(answer.contains(secret), "answer contains " + secret + ": " + answer);
            }
            for (String argv : argvs) {
                assertFalse(argv.contains(secret), "argv contains " + secret + ": " + argv);
            }
            for (Path dir : dirs) {
                try (Stream<Path> files = Files.walk(dir)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        assertFalse(Files.readString(file).contains(secret), file + " contains " + secret);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }
}
