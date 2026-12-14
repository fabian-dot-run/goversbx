package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Spec 0004 slice 1, S17, and slice 2, S4: a real GitLab credential, from inside the sandbox and
 * through the sbx proxy. The agent asks with request_credential, a human approves via the admin API,
 * the daemon mints a token with the host's signed-in {@code glab} and the proxy substitutes the
 * placeholder: the GitLab API answers 200, a widened scope rotates to generation 2 (a plain
 * {@code git clone} works through the kit's credential helper, the first token is revoked),
 * push_code lets a plain {@code git push} through, and a short expiry ends in 401. Without any grant
 * (sandbox b) a clone fails without prompting. Token values are never read - only the placeholder
 * ever appears here. Opt-in: needs GOVERSBX_E2E_GITLAB_PROJECT and glab signed in; the git part
 * needs the instance to be gitlab.com (the kit's default gitlabUrl).
 */
@Order(8)
@Tag("gitlab")
@ExtendWith(E2eSuite.class)
class GitLabCredentialTest {

    private static final String PLACEHOLDER = "goversbx-gitlab-token-placeholder-v1";

    @Test
    void approvedCredentialWorksInTheSandboxRotatesAndExpires() {
        E2eEnvironment env = E2eEnvironment.get();
        String project = env.config.gitlabProject;
        assumeTrue(project != null, "set GOVERSBX_E2E_GITLAB_PROJECT (e.g. group/project) to run the GitLab credential test");
        Daemon daemon = env.daemon();
        Sandbox sandbox = env.a;
        String cloneUrl = "https://gitlab.com/" + project + ".git";

        // 0. S4 without a grant: the kit's helper answers with the bare placeholder, git fails and
        //    never prompts (sandbox b holds no credential).
        Sbx.Result denied = env.b.sh(Map.of("GIT_TERMINAL_PROMPT", "0"), Duration.ofMinutes(2),
                "rm -rf /tmp/goversbx-e2e-clone && git clone -q " + cloneUrl
                        + " /tmp/goversbx-e2e-clone 2>&1; [ $? -eq 0 ] && echo CLONE-OK || echo CLONE-FAILED");
        assertEquals("CLONE-FAILED", denied.lastLine(), "git clone without a grant from inside " + env.b
                + ":\n" + denied.output());
        System.out.println("    git clone without a grant: " + denied.output().strip());

        // 1. read_project -> pending -> approve -> GitLab API answers 200 with the placeholder.
        sandbox.ensureServed();              // identity: the sandbox's own gateway registration (epic 0006)
        requestAndApprove(sandbox, daemon, project, "read_project", null);
        JsonNode generation1 = awaitCredential(daemon, sandbox, c -> c.path("generation").asInt() == 1);
        String host = generation1.path("instanceHost").asText("gitlab.com");
        long firstTokenId = generation1.path("tokenId").asLong();
        String apiStatus = awaitApiStatus(sandbox, host, project, "200", Duration.ofSeconds(60));
        assertEquals("200", apiStatus, "GitLab API with the placeholder token from inside " + sandbox);

        // 2. download_code -> generation 2: a plain git clone works (S4), generation 1's token is revoked.
        requestAndApprove(sandbox, daemon, project, "download_code", null);
        JsonNode generation2 = awaitCredential(daemon, sandbox, c -> c.path("generation").asInt() == 2);
        assertNotEquals(firstTokenId, generation2.path("tokenId").asLong(), "rotation must mint a new token");
        assertEquals("gitlab.com", host, "the git part of S4 needs gitlab.com (the kit's default gitlabUrl)");
        Sbx.Result clone = sandbox.sh(Map.of("GIT_TERMINAL_PROMPT", "0"), Duration.ofMinutes(2),
                "rm -rf /tmp/goversbx-e2e-clone && git clone -q " + cloneUrl + " /tmp/goversbx-e2e-clone 2>&1"
                        + " && ! grep -q " + PLACEHOLDER + " /tmp/goversbx-e2e-clone/.git/config"
                        + " && echo CLONE-OK || echo CLONE-FAILED");
        assertEquals("CLONE-OK", clone.lastLine(), "plain git clone with the kit's helper from inside " + sandbox
                + ":\n" + clone.output());
        assertTrue(awaitLog(daemon, "Revoked GitLab token " + firstTokenId, Duration.ofSeconds(30)),
                "generation 1's token " + firstTokenId + " was not revoked after rotation:\n" + daemon.logTail(40));

        // 3. push_code -> generation 3: a plain git push of an empty commit to a throwaway branch, deleted again.
        requestAndApprove(sandbox, daemon, project, "push_code", null);
        awaitCredential(daemon, sandbox, c -> c.path("generation").asInt() == 3);
        String branch = "goversbx-e2e-" + System.currentTimeMillis();
        Sbx.Result push = sandbox.sh(Map.of("GIT_TERMINAL_PROMPT", "0", "BRANCH", branch), Duration.ofMinutes(2),
                "cd /tmp/goversbx-e2e-clone && git -c user.name=goversbx-e2e -c user.email=e2e@goversbx.invalid"
                        + " commit -q --allow-empty -m 'goversbx e2e (S4), deleted right away' 2>&1"
                        + " && git push -q origin \"HEAD:refs/heads/$BRANCH\" 2>&1"
                        + " && git push -q origin --delete \"$BRANCH\" 2>&1 && echo PUSH-OK || echo PUSH-FAILED");
        assertEquals("PUSH-OK", push.lastLine(), "plain git push with the kit's helper from inside " + sandbox
                + " (branch " + branch + " may need deleting by hand):\n" + push.output());

        // 4. an approval with a 2-minute expiry -> generation 4 -> expired -> the API answers 401.
        //    A permission the held scope already covers is answered "Already held" at once (slice-1
        //    contract) - no request - so this step uses a permission the sandbox does not hold.
        requestAndApprove(sandbox, daemon, project, "create_branch", Instant.now().plus(Duration.ofMinutes(2)));
        JsonNode generation4 = awaitCredential(daemon, sandbox, c -> c.path("generation").asInt() == 4);
        long lastTokenId = generation4.path("tokenId").asLong();
        JsonNode expired = awaitCredential(daemon, sandbox, Duration.ofMinutes(4),
                c -> c.path("generation").asInt() == 4 && "expired".equalsIgnoreCase(c.path("state").asText()));
        System.out.println("    expired credential: " + expired);
        assertTrue(awaitLog(daemon, "Revoked GitLab token " + lastTokenId, Duration.ofSeconds(30)),
                "the expired token " + lastTokenId + " was not revoked on GitLab:\n" + daemon.logTail(40));
        assertEquals("401", awaitApiStatus(sandbox, host, project, "401", Duration.ofSeconds(60)),
                "GitLab API after expiry from inside " + sandbox);
    }

    /** request_credential (1 s wait) -> pending -> admin approve; returns the approved request view. */
    private static JsonNode requestAndApprove(Sandbox sandbox, Daemon daemon, String project, String permission,
                                              Instant expiresAt) {
        String args = "{\"provider\":\"gitlab\",\"resource\":\"" + project + "\",\"permissions\":[\"" + permission
                + "\"],\"reason\":\"goversbx e2e suite (S17/S4)\",\"timeoutSeconds\":1}";
        ToolResult pending = sandbox.callTool("request_credential", args, Duration.ofSeconds(90));
        if (pending.says("Already held")) {
            // The held credential covers the permission; answering without a request is the contract.
            assertTrue(pending.says("no request was needed"), pending + "\nDaemon log tail:\n" + daemon.logTail(40));
            return daemon.credentialOf(sandbox.name, "gitlab").orElseThrow(() -> new AssertionError(
                    "the Already held answer names a credential " + sandbox.name + " does not hold"));
        }
        assertTrue(pending.says("Still pending"), "expected a pending credential request: " + pending
                + "\nDaemon log tail:\n" + daemon.logTail(40));
        JsonNode approved = daemon.approveCredential(pending.requestId(), expiresAt);
        assertEquals("APPROVED", approved.path("status").asText(), approved.toString());
        return approved;
    }

    private static JsonNode awaitCredential(Daemon daemon, Sandbox sandbox, java.util.function.Predicate<JsonNode> condition) {
        return awaitCredential(daemon, sandbox, Duration.ofSeconds(30), condition);
    }

    private static JsonNode awaitCredential(Daemon daemon, Sandbox sandbox, Duration timeout,
                                            java.util.function.Predicate<JsonNode> condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            var credential = daemon.credentialOf(sandbox.name, "gitlab");
            if (credential.isPresent() && condition.test(credential.get())) {
                return credential.get();
            }
            if (System.nanoTime() > deadline) {
                return fail("credential of " + sandbox + " did not reach the expected state within " + timeout
                        + ": " + daemon.credentials() + "\nDaemon log tail:\n" + daemon.logTail(40));
            }
            Daemon.sleep(5000);
        }
    }

    /** Polls the in-sandbox GitLab API call until it answers {@code expected} (the proxy takes a moment). */
    private static String awaitApiStatus(Sandbox sandbox, String host, String project, String expected, Duration timeout) {
        String url = "https://" + host + "/api/v4/projects/" + URLEncoder.encode(project, StandardCharsets.UTF_8);
        long deadline = System.nanoTime() + timeout.toNanos();
        String code;
        do {
            Sbx.Result r = sandbox.sh("curl -s -o /dev/null -w '%{http_code}' --max-time 20 -H 'PRIVATE-TOKEN: "
                    + PLACEHOLDER + "' '" + url + "' 2>/dev/null || true");
            code = r.lastLine();
            if (code.equals(expected)) {
                return code;
            }
            Daemon.sleep(3000);
        } while (System.nanoTime() < deadline);
        return code;
    }

    private static boolean awaitLog(Daemon daemon, String needle, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!daemon.logContains(needle)) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Daemon.sleep(1000);
        }
        return true;
    }
}
