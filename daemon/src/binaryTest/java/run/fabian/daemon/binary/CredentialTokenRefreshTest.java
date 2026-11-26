package run.fabian.daemon.binary;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static run.fabian.daemon.binary.CredentialSupport.HOST;
import static run.fabian.daemon.binary.CredentialSupport.assertNoSecretAnywhere;
import static run.fabian.daemon.binary.CredentialSupport.request;

/**
 * S18: the user's glab token is refreshed through {@code glab api user} before a call when it is
 * about to expire, and once more after a 401 - never in a loop, and not at all when it is fresh.
 */
class CredentialTokenRefreshTest {

    private static final String REFRESH = "api user --hostname " + HOST;
    private static final String SHOP = "acme/shop";

    @Test
    void anExpiredGlabTokenIsRefreshedBeforeTheCall() {
        String refreshed = "fake-refreshed-oauth-token";
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST)
                .expiry(OffsetDateTime.now(ZoneOffset.ofHours(1)).minusMinutes(10).toString())
                .refreshesTo(refreshed);
        try (FakeGitLab gitlab = FakeGitLab.start().project(SHOP, 42).acceptUserToken(refreshed);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            String answer = pendingAnswer(daemon.asSandbox("refresh-past"));

            assertTrue(glab.calls().contains(REFRESH), glab.calls().toString());
            assertTrue(gitlab.requests().stream().allMatch(r -> ("Bearer " + refreshed).equals(r.authorization())),
                    "every GitLab call carries the refreshed token: " + gitlab.requests());
            assertNoSecretAnywhere(daemon, sbx, glab, List.of(answer), List.of(), refreshed, FakeGlab.USER_TOKEN);
        }
    }

    @Test
    void aFreshGlabTokenCausesNoRefresh() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST).expiry(OffsetDateTime.now(ZoneOffset.ofHours(1)).plusHours(2).toString());
        try (FakeGitLab gitlab = FakeGitLab.start().project(SHOP, 42);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            pendingAnswer(daemon.asSandbox("refresh-fresh"));

            assertTrue(glab.calls().contains("config get oauth2_expiry_date --host " + HOST), glab.calls().toString());
            assertFalse(glab.calls().contains(REFRESH), glab.calls().toString());
        }
    }

    @Test
    void oneRejectionIsRefreshedAndRetriedOnce() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = FakeGitLab.start().project(SHOP, 42).unauthorizedNext(1);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            pendingAnswer(daemon.asSandbox("refresh-401"));

            assertEquals(1, glab.calls().stream().filter(REFRESH::equals).count(), glab.calls().toString());
        }
    }

    @Test
    void aSecondRejectionEndsWithNotAcceptedAfterExactlyOneRefresh() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = FakeGitLab.start().project(SHOP, 42).unauthorizedNext(2);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            JsonNode response = request(daemon.asSandbox("refresh-twice"), SHOP, List.of("read_project"), 1);

            assertTrue(Mcp.isToolError(response), response.toString());
            assertTrue(Mcp.text(response).contains("the GitLab token from glab is not accepted"), Mcp.text(response));
            assertEquals(1, glab.calls().stream().filter(REFRESH::equals).count(), glab.calls().toString());
            assertEquals(2, gitlab.requests().size(), "one call and one retry, no loop: " + gitlab.requests());
            assertEquals(0, daemon.adminJson("/api/credential-requests").size());
        }
    }

    /** A request that got through to GitLab (describe etc.) and now waits for a human. */
    private static String pendingAnswer(Mcp sandbox) {
        JsonNode response = request(sandbox, SHOP, List.of("read_project"), 1);
        String text = Mcp.text(response);
        assertFalse(Mcp.isToolError(response), text);
        assertTrue(text.startsWith("Still pending"), text);
        return text;
    }
}
