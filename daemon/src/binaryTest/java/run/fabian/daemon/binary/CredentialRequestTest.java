package run.fabian.daemon.binary;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static run.fabian.daemon.binary.CredentialSupport.EXPIRY;
import static run.fabian.daemon.binary.CredentialSupport.HOST;
import static run.fabian.daemon.binary.CredentialSupport.PLACEHOLDER;
import static run.fabian.daemon.binary.CredentialSupport.approve;
import static run.fabian.daemon.binary.CredentialSupport.approveOk;
import static run.fabian.daemon.binary.CredentialSupport.assertNoSecretAnywhere;
import static run.fabian.daemon.binary.CredentialSupport.awaitPendingCredential;
import static run.fabian.daemon.binary.CredentialSupport.credentialSecretCalls;
import static run.fabian.daemon.binary.CredentialSupport.expiresAtBody;
import static run.fabian.daemon.binary.CredentialSupport.request;
import static run.fabian.daemon.binary.CredentialSupport.requestArgs;
import static run.fabian.daemon.binary.CredentialSupport.requestIdOf;
import static run.fabian.daemon.binary.CredentialSupport.setCustom;
import static run.fabian.daemon.binary.DaemonProcess.env;
import static run.fabian.daemon.binary.DaemonProcess.parse;

/**
 * Credential requests (epic 0004 slice 1, scenarios S6-S14, S16, S19) against a daemon wired to a
 * fake GitLab instance, a fake glab and {@link FakeSbx}.
 */
class CredentialRequestTest {

    private static final String SHOP = "acme/shop";

    private static FakeGitLab gitLab() {
        return FakeGitLab.start().project(SHOP, 42).project("acme/docs", 43).group("acme", 7);
    }

    // ---- S6 ------------------------------------------------------------------------------------

    @Test
    void permissionsAreListedLevelByLevelAndUnknownNamesNameTheValidOnes() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab(); DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-list");

            String providers = list(sandbox, Mcp.args());
            assertTrue(providers.contains("- gitlab (" + HOST + ") usable, placeholder " + PLACEHOLDER), providers);
            assertTrue(providers.contains(", API " + gitlab.url() + "/api/v4"), providers);

            String categories = list(sandbox, Mcp.args("provider", "gitlab"));
            assertTrue(categories.startsWith("Categories of gitlab:"), categories);
            assertTrue(categories.contains("- repository: Repository ("), categories);
            assertTrue(categories.contains("- projects: Projects ("), categories);

            String resources = list(sandbox, Mcp.args("provider", "gitlab", "category", "repository"));
            assertTrue(resources.contains("- code: Code - Grants the ability to download, push, and read code via Git."), resources);

            String permissions = list(sandbox, Mcp.args("provider", "gitlab", "category", "repository", "resource", "code"));
            assertTrue(permissions.contains("- download_code: Grants the ability to pull/clone code from a repository via Git (on project/group)"), permissions);
            assertTrue(permissions.contains("- push_code: "), permissions);
            assertTrue(permissions.contains("Next: request_credential(provider=\"gitlab\""), permissions);

            String byDescription = list(sandbox, Mcp.args("provider", "gitlab", "query", "clone"));
            assertTrue(byDescription.contains("- download_code [Repository / Code]: "), byDescription);
            assertEquals(1, byDescription.lines().filter(l -> l.startsWith("- ")).count(), byDescription);
            String byName = list(sandbox, Mcp.args("provider", "gitlab", "query", "read"));
            assertEquals(20, byName.lines().filter(l -> l.startsWith("- ")).count(), "max 20: " + byName);

            JsonNode unknownProvider = sandbox.callTool("list_credential_permissions", Mcp.args("provider", "github"));
            assertTrue(Mcp.isToolError(unknownProvider), unknownProvider.toString());
            assertTrue(Mcp.text(unknownProvider).contains("unknown provider 'github'; providers: gitlab"), Mcp.text(unknownProvider));

            JsonNode unknownCategory = sandbox.callTool("list_credential_permissions", Mcp.args("provider", "gitlab", "category", "nope"));
            assertTrue(Mcp.isToolError(unknownCategory), unknownCategory.toString());
            String categoryError = Mcp.text(unknownCategory);
            assertTrue(categoryError.contains("unknown category 'nope'") && categoryError.contains("repository"), categoryError);

            JsonNode unknownResource = sandbox.callTool("list_credential_permissions",
                    Mcp.args("provider", "gitlab", "category", "repository", "resource", "nope"));
            assertTrue(Mcp.isToolError(unknownResource), unknownResource.toString());
            String resourceError = Mcp.text(unknownResource);
            assertTrue(resourceError.contains("unknown resource type 'nope'") && resourceError.contains("code"), resourceError);

            // The catalog is fetched with the user's token, once, and cached.
            List<FakeGitLab.Recorded> catalogCalls = gitlab.requests("POST", "/api/graphql");
            assertEquals(1, catalogCalls.size(), catalogCalls.toString());
            assertEquals("Bearer " + FakeGlab.USER_TOKEN, catalogCalls.getFirst().authorization());
            assertTrue(catalogCalls.getFirst().body().contains("accessTokenPermissions"), catalogCalls.getFirst().body());
        }
    }

    private static String list(Mcp sandbox, Map<String, Object> args) {
        JsonNode response = sandbox.callTool("list_credential_permissions", args);
        assertFalse(Mcp.isToolError(response), response.toString());
        return Mcp.text(response);
    }

    // ---- S7 ------------------------------------------------------------------------------------

    @Test
    void invalidRequestsAreRefusedWithoutARequestOrAMint() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab(); DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-refused");

            assertToolError(request(sandbox, SHOP, List.of("read_project", "frobnicate_code"), 5),
                    "not in the gitlab permission catalog: frobnicate_code");
            assertToolError(sandbox.callTool("request_credential", Mcp.args("provider", "github", "resource", SHOP,
                    "permissions", List.of("read_project"), "reason", "binary test", "timeoutSeconds", 5)),
                    "unknown provider 'github'; providers: gitlab");
            assertToolError(request(sandbox, "acme/missing", List.of("read_project"), 5),
                    "no such project or group visible to the user: acme/missing");
            assertToolError(request(sandbox, SHOP, List.of("create_project"), 5),
                    "cannot be granted on a project (acme/shop): create_project");

            assertEquals(0, daemon.adminJson("/api/credential-requests").size());
            assertEquals(List.of(), gitlab.mints());
            assertEquals(List.of(), credentialSecretCalls(sbx));
        }
    }

    private static void assertToolError(JsonNode response, String expected) {
        assertTrue(Mcp.isToolError(response), response.toString());
        assertTrue(Mcp.text(response).contains(expected), Mcp.text(response));
    }

    // ---- S8 ------------------------------------------------------------------------------------

    @Test
    void approvalMintsExactlyTheGrantAndTheTokenReachesSbxOnlyOnStdin() throws IOException {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        Path stateDir = Files.createTempDirectory("goversbx-state");
        List<String> answers = new ArrayList<>();
        try (FakeGitLab gitlab = gitLab();
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, env("GOVERSBX_STATE_DIR", stateDir.toString()))) {
            Mcp sandbox = daemon.asSandbox("cred-s8");
            CompletableFuture<JsonNode> call = sandbox.callToolAsync("request_credential",
                    requestArgs(SHOP, List.of("read_project", "push_code", "download_code"), 60));

            JsonNode pending = awaitPendingCredential(daemon, "cred-s8", call);
            answers.add(pending.toString());
            assertEquals("gitlab", pending.path("provider").asText());
            assertEquals("binary test", pending.path("reason").asText());
            assertEquals(8, pending.path("requestedExpiresInHours").asInt());
            JsonNode resource = pending.path("resource");
            assertEquals(SHOP, resource.path("path").asText());
            assertEquals("project", resource.path("kind").asText());
            assertEquals(42, resource.path("id").asLong());
            assertEquals(gitlab.url() + "/" + SHOP, resource.path("webUrl").asText());
            assertEquals(List.of("read_project", "push_code", "download_code"),
                    pending.path("requested").findValuesAsText("name"));
            assertEquals("Grants the ability to read projects", pending.path("requested").get(0).path("description").asText());

            Instant expiresAt = Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS);
            HttpResponse<String> approved = approve(daemon, pending.path("id").asText(),
                    "{\"permissions\":[\"read_project\",\"download_code\"],\"expiresAt\":\"" + expiresAt
                            + "\",\"decidedBy\":\"binary-test\"}");
            assertEquals(200, approved.statusCode(), approved.body());
            answers.add(approved.body());
            JsonNode decided = parse(approved.body());
            assertEquals("APPROVED", decided.path("status").asText());
            assertEquals(List.of("read_project", "download_code"), textList(decided.path("granted")));

            String text = Mcp.text(call.join());
            answers.add(text);
            assertTrue(text.startsWith("Approved - this sandbox's GitLab credential now covers acme/shop: download_code, read_project until "
                    + EXPIRY.format(expiresAt) + ". Use the placeholder " + PLACEHOLDER + " as the token"), text);
            assertTrue(text.contains("Not granted (left out by the human): acme/shop: push_code."), text);
            assertTrue(text.contains(" to " + gitlab.url() + "/api/v4"), "the API URL of the instance: " + text);
            assertTrue(text.contains("plain " + gitlab.url() + "/... URLs"), "git with plain instance URLs: " + text);

            // GitLab: one mint, exactly the grant, expiring the day after; every call with the user's token.
            List<JsonNode> mints = gitlab.mints();
            assertEquals(1, mints.size(), mints.toString());
            JsonNode mint = mints.getFirst();
            assertEquals("goversbx-cred-s8-1", mint.path("name").asText());
            assertEquals(LocalDate.ofInstant(expiresAt, ZoneOffset.UTC).plusDays(1).toString(), mint.path("expires_at").asText());
            assertEquals(parse("[{\"access\":\"selected_memberships\",\"permissions\":[\"download_code\",\"read_project\"],\"project_ids\":[42]}]"),
                    mint.path("granular_scopes"));
            gitlab.requests().forEach(r -> assertEquals("Bearer " + FakeGlab.USER_TOKEN, r.authorization(), r.toString()));

            JsonNode credentials = daemon.adminJson("/api/credentials");
            answers.add(credentials.toString());
            assertEquals(1, credentials.size(), credentials.toString());
            JsonNode credential = credentials.get(0);
            long tokenId = credential.path("tokenId").asLong();
            assertEquals("cred-s8", credential.path("sandbox").asText());
            assertEquals(HOST, credential.path("instanceHost").asText());
            assertEquals(PLACEHOLDER, credential.path("placeholder").asText());
            assertEquals(1, credential.path("generation").asInt());
            assertEquals("active", credential.path("state").asText());
            assertEquals(expiresAt, Instant.parse(credential.path("expiresAt").asText()));

            // sbx: the minted value only ever on stdin.
            String minted = "glpat-fake-" + tokenId;
            assertEquals(List.of(setCustom("cred-s8", HOST, minted)), credentialSecretCalls(sbx));

            String listed = Mcp.text(sandbox.callTool("list_credentials", Map.of()));
            answers.add(listed);
            assertTrue(listed.startsWith("GitLab (" + HOST + "): acme/shop: download_code, read_project until "
                    + EXPIRY.format(expiresAt) + ". Use the placeholder " + PLACEHOLDER), listed);
            assertTrue(listed.contains(" to " + gitlab.url() + "/api/v4"), listed);
            assertTrue(listed.contains("plain " + gitlab.url() + "/... URLs"), listed);

            String status = Mcp.text(sandbox.callTool("check_credential_status", Mcp.args("requestId", pending.path("id").asText())));
            answers.add(status);
            assertTrue(status.startsWith("Approved - "), status);

            for (String path : List.of("/api/credential-requests", "/api/requests", "/api/providers/gitlab")) {
                answers.add(daemon.adminJson(path).toString());
            }
            assertTrue(Files.exists(stateDir.resolve("credentials.json")), "credentials.json in the state dir");
            assertNoSecretAnywhere(daemon, sbx, glab, answers, List.of(stateDir), minted, FakeGlab.USER_TOKEN);
        }
    }

    private static List<String> textList(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    // ---- S9 + pending answer + check_credential_status ------------------------------------------

    @Test
    void aSecondApprovalRotatesToTheUnionUnderTheSamePlaceholderAndRevokesTheOldToken() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        List<List<String>> sbxCallsAtRevoke = new CopyOnWriteArrayList<>();
        try (FakeGitLab gitlab = gitLab().onRequest(r -> {
                if (r.method().equals("DELETE")) {
                    sbxCallsAtRevoke.add(sbx.calls());
                }
            });
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-rot");

            // First request: answered while still pending, then checked.
            String pendingText = Mcp.text(request(sandbox, SHOP, List.of("read_project"), 1));
            String firstId = requestIdOf(pendingText);
            assertEquals("Still pending - no human decision yet. Check back later with check_credential_status(requestId=\""
                    + firstId + "\").", pendingText);
            assertTrue(Mcp.text(sandbox.callTool("check_credential_status", Mcp.args("requestId", firstId))).startsWith("Still pending"));
            approveOk(daemon, firstId, "{}");
            String checked = Mcp.text(sandbox.callTool("check_credential_status", Mcp.args("requestId", firstId)));
            assertTrue(checked.startsWith("Approved - this sandbox's GitLab credential now covers acme/shop: read_project until "), checked);
            assertTrue(checked.contains(PLACEHOLDER) && checked.endsWith("requestId=" + firstId), checked);
            // Another sandbox does not see it.
            JsonNode foreign = daemon.asSandbox("cred-other").callTool("check_credential_status", Mcp.args("requestId", firstId));
            assertTrue(Mcp.isToolError(foreign) && Mcp.text(foreign).contains("Unknown requestId"), foreign.toString());
            long firstToken = daemon.adminJson("/api/credentials").get(0).path("tokenId").asLong();

            // Second request on another project: mint(old ∪ new), same placeholder, then revoke the old token.
            CompletableFuture<JsonNode> second = sandbox.callToolAsync("request_credential",
                    requestArgs("acme/docs", List.of("download_code"), 60));
            JsonNode pending = awaitPendingCredential(daemon, "cred-rot", second);
            assertEquals("read_project", pending.path("current").path("scope").get(0).path("permissions").get(0).asText(),
                    "the request shows the current scope: " + pending);
            approveOk(daemon, pending.path("id").asText(), "{}");
            String text = Mcp.text(second.join());
            assertTrue(text.startsWith("Approved - this sandbox's GitLab credential now covers "), text);
            assertTrue(text.contains("acme/shop: read_project") && text.contains("acme/docs: download_code"), text);

            List<JsonNode> mints = gitlab.mints();
            assertEquals(2, mints.size());
            assertEquals("goversbx-cred-rot-2", mints.get(1).path("name").asText());
            Set<JsonNode> union = new HashSet<>();
            mints.get(1).path("granular_scopes").forEach(union::add);
            assertEquals(Set.of(
                    parse("{\"access\":\"selected_memberships\",\"permissions\":[\"read_project\"],\"project_ids\":[42]}"),
                    parse("{\"access\":\"selected_memberships\",\"permissions\":[\"download_code\"],\"project_ids\":[43]}")), union);

            JsonNode credential = daemon.adminJson("/api/credentials").get(0);
            long secondToken = credential.path("tokenId").asLong();
            assertEquals(2, credential.path("generation").asInt());
            assertEquals(List.of(setCustom("cred-rot", HOST, "glpat-fake-" + firstToken),
                    setCustom("cred-rot", HOST, "glpat-fake-" + secondToken)), credentialSecretCalls(sbx));
            assertEquals(List.of(firstToken), gitlab.revoked());
            assertEquals(1, sbxCallsAtRevoke.size());
            assertTrue(sbxCallsAtRevoke.getFirst().contains(setCustom("cred-rot", HOST, "glpat-fake-" + secondToken)),
                    "the old token is revoked only after the new one is in the sandbox: " + sbxCallsAtRevoke);

            String listed = Mcp.text(sandbox.callTool("list_credentials", Map.of()));
            assertTrue(listed.contains("acme/shop: read_project") && listed.contains("acme/docs: download_code")
                    && listed.contains(PLACEHOLDER), listed);
        }
    }

    // ---- S10 -----------------------------------------------------------------------------------

    @Test
    void alreadyHeldPermissionsAreApprovedAtOnceWithoutARequestOrAMint() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab(); DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-held");
            CompletableFuture<JsonNode> first = sandbox.callToolAsync("request_credential",
                    requestArgs(SHOP, List.of("read_project", "download_code"), 60));
            approveOk(daemon, awaitPendingCredential(daemon, "cred-held", first).path("id").asText(), "{}");
            first.join();

            JsonNode again = request(sandbox, SHOP, List.of("download_code"), 60);
            assertFalse(Mcp.isToolError(again), again.toString());
            String text = Mcp.text(again);
            assertTrue(text.startsWith("Approved - this sandbox's GitLab credential now covers acme/shop: download_code, read_project until "), text);
            assertTrue(text.contains(PLACEHOLDER) && text.endsWith("(Already held - no request was needed.)"), text);

            assertEquals(1, daemon.adminJson("/api/credential-requests").size());
            assertEquals(1, gitlab.mints().size());
            assertEquals(1, credentialSecretCalls(sbx).size());
        }
    }

    // ---- security review finding 2: a credential belongs to a sandbox incarnation ----------------

    @Test
    void aSandboxCreatedAgainUnderItsNameDoesNotInheritTheCredential() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab(); DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            sbx.lsJson(lsRow("cred-again", "first-incarnation"));
            Mcp first = daemon.asSandbox("cred-again");
            CompletableFuture<JsonNode> call = first.callToolAsync("request_credential",
                    requestArgs(SHOP, List.of("read_project", "push_code"), 60));
            approveOk(daemon, awaitPendingCredential(daemon, "cred-again", call).path("id").asText(), "{}");
            call.join();
            long oldToken = daemon.adminJson("/api/credentials").get(0).path("tokenId").asLong();

            // Removed and created again under the same name: sbx ls reports a new id, the launcher registers it.
            sbx.lsJson(lsRow("cred-again", "second-incarnation"));
            Mcp second = daemon.asSandbox("cred-again");
            assertEquals("This sandbox holds no credentials. Request one with request_credential.",
                    Mcp.text(second.callTool("list_credentials", Map.of())));
            CompletableFuture<JsonNode> again = second.callToolAsync("request_credential",
                    requestArgs(SHOP, List.of("read_project"), 60));
            JsonNode pending = awaitPendingCredential(daemon, "cred-again", again);   // a request, not "already held"
            assertTrue(pending.path("current").isNull(), "the old scope is not shown as held: " + pending);
            assertEquals(List.of(oldToken), gitlab.revoked(), "the removed sandbox's token is revoked");
            assertEquals("revoked", daemon.adminJson("/api/credentials").get(0).path("state").asText());

            approveOk(daemon, pending.path("id").asText(), "{}");
            String text = Mcp.text(again.join());
            assertTrue(text.startsWith("Approved - this sandbox's GitLab credential now covers acme/shop: read_project until "),
                    "push_code not carried over: " + text);
            assertEquals(parse("[{\"access\":\"selected_memberships\",\"permissions\":[\"read_project\"],\"project_ids\":[42]}]"),
                    gitlab.mints().get(1).path("granular_scopes"), "nothing merged into the new token");
            assertEquals(List.of(oldToken), gitlab.revoked(), "revoked once");
            // The old incarnation's token still resolves to it - and it holds nothing.
            assertEquals("This sandbox holds no credentials. Request one with request_credential.",
                    Mcp.text(first.callTool("list_credentials", Map.of())));
        }
    }

    private static String lsRow(String name, String id) {
        return "[{\"name\":\"" + name + "\",\"id\":\"" + id + "\",\"status\":\"running\",\"agent\":\"claude\"}]";
    }

    // ---- S11 -----------------------------------------------------------------------------------

    @Test
    void anUnregisteredIdentityIsToldToRetryAndCreatesNothing() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab(); DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp stranger = daemon.mcp("not-a-registered-identity-token").initialize();
            for (String tool : List.of("list_credential_permissions", "request_credential", "check_credential_status",
                    "list_credentials")) {
                Map<String, Object> args = switch (tool) {
                    case "list_credential_permissions" -> Mcp.args("provider", "gitlab");
                    case "request_credential" -> requestArgs(SHOP, List.of("read_project"), 5);
                    case "check_credential_status" -> Mcp.args("requestId", UUID.randomUUID().toString());
                    default -> Map.of();
                };
                JsonNode response = stranger.callTool(tool, args);
                assertFalse(Mcp.isToolError(response), response.toString());
                String text = Mcp.text(response);
                assertTrue(text.contains("isn't registered with the daemon yet") && text.contains("Please retry " + tool), text);
            }
            assertEquals(0, daemon.adminJson("/api/credential-requests").size());
            assertEquals(List.of(), gitlab.requests());
        }
    }

    // ---- S12 -----------------------------------------------------------------------------------

    @Test
    void aDryRunDaemonRefusesCredentialRequestsAndRecordsNothing() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab();
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, env("GOVERSBX_SBX_DRY_RUN", "true"))) {
            Mcp sandbox = daemon.asSandbox("cred-dry");
            JsonNode response = request(sandbox, SHOP, List.of("read_project"), 5);
            assertTrue(Mcp.isToolError(response), response.toString());
            assertEquals("credential requests need the daemon in real mode (GOVERSBX_SBX_DRY_RUN=false)", Mcp.text(response));
            assertEquals(0, daemon.adminJson("/api/credential-requests").size());
            assertEquals(List.of(), gitlab.requests());
            assertEquals(List.of(), credentialSecretCalls(sbx));

            // Browsing still works in dry-run.
            assertTrue(list(sandbox, Mcp.args("provider", "gitlab")).startsWith("Categories of gitlab:"));
        }
    }

    // ---- S13 -----------------------------------------------------------------------------------

    @Test
    void withoutATokenSourceTheToolsNameTheDashboardSetupAndASavedCommandMakesRequestsWork() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST).noToken();
        String setupToken = "fake-setup-command-token";
        List<String> answers = new ArrayList<>();
        try (FakeGitLab gitlab = gitLab().acceptUserToken(setupToken);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-setup");
            JsonNode refused = request(sandbox, SHOP, List.of("read_project"), 5);
            assertTrue(Mcp.isToolError(refused), refused.toString());
            String refusal = Mcp.text(refused);
            assertTrue(refusal.contains("glab is not logged in to " + HOST) && refusal.contains("set it up once in the goversbx dashboard"), refusal);

            HttpResponse<String> requests = daemon.get(daemon.admin("/api/credential-requests"));
            assertEquals(200, requests.statusCode(), requests.body());
            assertEquals("[]", requests.body());
            JsonNode before = daemon.adminJson("/api/providers/gitlab");
            assertFalse(before.path("usable").asBoolean(), before.toString());
            assertEquals("none", before.path("source").asText(), before.toString());

            // A command whose token GitLab refuses is not saved.
            HttpResponse<String> wrong = daemon.postJson(daemon.admin("/api/providers/gitlab"), setupBody(gitlab,
                    CredentialSupport.printingScript("not-the-right-token")));
            assertEquals(400, wrong.statusCode(), wrong.body());
            assertFalse(parse(wrong.body()).path("usable").asBoolean(), wrong.body());
            assertTrue(Mcp.isToolError(request(sandbox, SHOP, List.of("read_project"), 5)));

            HttpResponse<String> saved = daemon.postJson(daemon.admin("/api/providers/gitlab"), setupBody(gitlab,
                    CredentialSupport.printingScript(setupToken)));
            answers.add(saved.body());
            assertEquals(200, saved.statusCode(), saved.body());
            JsonNode status = parse(saved.body());
            assertTrue(status.path("usable").asBoolean(), saved.body());
            assertEquals("command", status.path("source").asText());
            assertEquals("binary-test", status.path("user").asText());

            String pending = Mcp.text(request(sandbox, SHOP, List.of("read_project"), 1));
            answers.add(pending);
            assertTrue(pending.startsWith("Still pending"), pending);
            assertEquals(1, daemon.adminJson("/api/credential-requests?status=PENDING").size());
            answers.add(daemon.adminJson("/api/providers/gitlab").toString());
            assertNoSecretAnywhere(daemon, sbx, glab, answers, List.of(), setupToken);
        }
    }

    private static String setupBody(FakeGitLab gitlab, Path command) {
        return DaemonProcess.JSON.createObjectNode().put("url", gitlab.url()).put("tokenCommand", command.toString()).toString();
    }

    // ---- S14 -----------------------------------------------------------------------------------

    @Test
    void approvalOpensTheInstanceHostOnceAndTheNetworkListShowsWhy() throws IOException {
        // The network rules refuse IP literals and bare loopback names as hosts, so this test gives the
        // fake GitLab a real-looking name through a JVM hosts file - which only a JVM daemon reads. The
        // daemon's JAVA_TOOL_OPTIONS are replaced, not extended: an inherited proxy (dev sandbox) would
        // otherwise get the call, and its host is not in that file.
        assumeTrue(DaemonProcess.runsOnJvm(), "needs the daemon on a JVM (jdk.net.hosts.file)");
        String host = "gitlab.binary-test";
        Path hosts = Files.createTempFile("hosts", ".txt");
        Files.writeString(hosts, "127.0.0.1 " + host + "\n127.0.0.1 localhost\n::1 localhost\n");
        String toolOptions = "-Djdk.net.hosts.file=" + hosts;

        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(host);
        try (FakeGitLab gitlab = gitLab();
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, env(
                     "GOVERSBX_GITLAB_URL", "http://" + host + ":" + gitlab.port(),
                     "JAVA_TOOL_OPTIONS", toolOptions))) {
            Mcp sandbox = daemon.asSandbox("cred-net");
            CompletableFuture<JsonNode> first = sandbox.callToolAsync("request_credential",
                    requestArgs(SHOP, List.of("read_project"), 60));
            String firstId = awaitPendingCredential(daemon, "cred-net", first).path("id").asText();
            approveOk(daemon, firstId, "{}");
            assertTrue(Mcp.text(first.join()).startsWith("Approved - "));
            CompletableFuture<JsonNode> second = sandbox.callToolAsync("request_credential",
                    requestArgs("acme/docs", List.of("read_project"), 60));
            approveOk(daemon, awaitPendingCredential(daemon, "cred-net", second).path("id").asText(), "{}");
            assertTrue(Mcp.text(second.join()).startsWith("Approved - "));

            List<String> policyCalls = sbx.calls().stream().filter(c -> c.startsWith("policy ")).toList();
            assertEquals(List.of("policy allow network " + host + " --sandbox cred-net --no-input"), policyCalls);
            long tokenId = daemon.adminJson("/api/credentials").get(0).path("tokenId").asLong();
            assertEquals(setCustom("cred-net", host, "glpat-fake-" + tokenId), credentialSecretCalls(sbx).getLast());

            List<JsonNode> network = daemon.requestsFor(host);
            assertEquals(1, network.size(), network.toString());
            assertEquals("APPROVED", network.getFirst().path("status").asText());
            assertEquals("credential request " + firstId, network.getFirst().path("reason").asText());
            assertEquals("cred-net", network.getFirst().path("sandboxName").asText());
            assertEquals("goversbx", network.getFirst().path("decidedBy").asText());
        }
    }

    // ---- S16 -----------------------------------------------------------------------------------

    @Test
    void theAdminApiRefusesGrantsOutsideTheRequestOrRangeAndUnknownIds() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab(); DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-admin");
            String id = requestIdOf(Mcp.text(request(sandbox, SHOP, List.of("read_project"), 1)));

            HttpResponse<String> outside = approve(daemon, id, "{\"permissions\":[\"read_project\",\"push_code\"]}");
            assertEquals(400, outside.statusCode(), outside.body());
            assertTrue(parse(outside.body()).path("error").asText().contains("push_code"), outside.body());
            HttpResponse<String> tooLong = approve(daemon, id, expiresAtBody(Instant.now().plus(Duration.ofDays(8))));
            assertEquals(400, tooLong.statusCode(), tooLong.body());
            assertTrue(parse(tooLong.body()).path("error").asText().contains("expiresAt"), tooLong.body());
            HttpResponse<String> tooShort = approve(daemon, id, expiresAtBody(Instant.now().plusSeconds(10)));
            assertEquals(400, tooShort.statusCode(), tooShort.body());

            assertEquals(404, daemon.postJson(daemon.admin("/api/requests/" + id + "/approve"), "{}").statusCode());
            assertEquals(404, daemon.postJson(daemon.admin("/api/requests/" + id + "/deny"), "{}").statusCode());
            assertEquals(404, approve(daemon, UUID.randomUUID().toString(), "{}").statusCode());

            assertEquals("PENDING", daemon.adminJson("/api/credential-requests").get(0).path("status").asText());
            assertEquals(List.of(), gitlab.mints());

            HttpResponse<String> denied = daemon.postJson(daemon.admin("/api/credential-requests/" + id + "/deny"),
                    "{\"decidedBy\":\"binary-test\"}");
            assertEquals(200, denied.statusCode(), denied.body());
            assertEquals("DENIED", parse(denied.body()).path("status").asText());
            assertEquals("Denied - the GitLab credential was not extended (acme/shop: read_project). Nothing changed for this sandbox. requestId=" + id,
                    Mcp.text(sandbox.callTool("check_credential_status", Mcp.args("requestId", id))));
            assertEquals(409, approve(daemon, id, "{}").statusCode());
            assertEquals(List.of(), gitlab.mints());
        }
    }

    // ---- S19 -----------------------------------------------------------------------------------

    @Test
    void aMintAnsweredInactiveFailsTheApprovalRevokesTheTokenAndLeavesTheRequestPending() {
        FakeSbx sbx = FakeSbx.create();
        FakeGlab glab = FakeGlab.create(HOST);
        try (FakeGitLab gitlab = gitLab().mintInactive(true);
             DaemonProcess daemon = DaemonProcess.start(sbx, glab, gitlab, Map.of())) {
            Mcp sandbox = daemon.asSandbox("cred-inactive");
            String id = requestIdOf(Mcp.text(request(sandbox, SHOP, List.of("read_project"), 1)));

            HttpResponse<String> failed = approve(daemon, id, "{}");
            assertEquals(502, failed.statusCode(), failed.body());
            String error = parse(failed.body()).path("error").asText();
            assertTrue(error.contains("inactive") && error.contains("revoked"), error);

            assertEquals(1, gitlab.mints().size());
            assertEquals(List.of(1001L), gitlab.revoked());   // the fake numbers its tokens from 1001
            assertEquals(List.of(), credentialSecretCalls(sbx));
            assertEquals("PENDING", daemon.adminJson("/api/credential-requests").get(0).path("status").asText());
            assertEquals(0, daemon.adminJson("/api/credentials").size());
            assertTrue(Mcp.text(sandbox.callTool("check_credential_status", Mcp.args("requestId", id))).startsWith("Still pending"));

            // The human may retry once GitLab mints properly.
            gitlab.mintInactive(false);
            approveOk(daemon, id, "{}");
            assertEquals(List.of(setCustom("cred-inactive", HOST, "glpat-fake-1002")), credentialSecretCalls(sbx));
        }
    }
}
