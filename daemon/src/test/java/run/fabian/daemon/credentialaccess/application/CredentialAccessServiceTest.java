package run.fabian.daemon.credentialaccess.application;

import org.junit.jupiter.api.Test;
import run.fabian.daemon.credentialaccess.api.CredentialRequestOutcome;
import run.fabian.daemon.credentialaccess.api.CredentialRequestRejectedException;
import run.fabian.daemon.credentialaccess.api.CredentialRequestStatus;
import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.credentialaccess.api.CredentialView;
import run.fabian.daemon.credentialaccess.api.CredentialsUnavailableException;
import run.fabian.daemon.credentialaccess.api.ScopeEntryView;
import run.fabian.daemon.credentialaccess.application.port.CredentialProvider;
import run.fabian.daemon.credentialaccess.application.port.CredentialStore;
import run.fabian.daemon.credentialaccess.application.port.CredentialStoreException;
import run.fabian.daemon.credentialaccess.application.port.HostAccessPort;
import run.fabian.daemon.credentialaccess.application.port.ProviderException;
import run.fabian.daemon.credentialaccess.application.port.ProviderStatus;
import run.fabian.daemon.credentialaccess.application.port.ResourceNotFoundException;
import run.fabian.daemon.credentialaccess.application.port.SandboxSecretPort;
import run.fabian.daemon.credentialaccess.application.port.SecretOperationException;
import run.fabian.daemon.credentialaccess.domain.AlreadyDecidedException;
import run.fabian.daemon.credentialaccess.domain.CredentialState;
import run.fabian.daemon.credentialaccess.domain.MintedToken;
import run.fabian.daemon.credentialaccess.domain.PendingRevoke;
import run.fabian.daemon.credentialaccess.domain.Permission;
import run.fabian.daemon.credentialaccess.domain.PermissionCatalog;
import run.fabian.daemon.credentialaccess.domain.ResourceKind;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.SandboxCredential;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** S3-S5 (approval as rotation, failure handling, expiry) plus the request checks they rely on. */
class CredentialAccessServiceTest {

    private static final String SANDBOX = "sandbox-1";
    /** The sbx ls id of {@link #SANDBOX}'s incarnation. */
    private static final String SANDBOX_ID = "id-1";
    private static final String API_URL = "https://gitlab.com/api/v4";
    private static final String PLACEHOLDER = "goversbx-gitlab-token-placeholder-v1";
    private static final Instant START = Instant.parse("2026-11-24T10:00:00Z");

    private static final ResourceRef SHOP = new ResourceRef("acme/shop", ResourceKind.PROJECT, 1, "https://gitlab.com/acme/shop");
    private static final ResourceRef DOCS = new ResourceRef("acme/docs", ResourceKind.PROJECT, 2, "https://gitlab.com/acme/docs");
    private static final ResourceRef GROUP = new ResourceRef("acme", ResourceKind.GROUP, 10, "https://gitlab.com/acme");

    private static final PermissionCatalog CATALOG = new PermissionCatalog(List.of(
            permission("read_project", "project", "Project", "project", "Project", "Read the project", "PROJECT"),
            permission("download_code", "code", "Code", "repository", "Repository", "Clone and pull", "PROJECT"),
            permission("push_code", "code", "Code", "repository", "Repository", "Push to branches", "PROJECT"),
            permission("read_group", "group", "Group", "group", "Group", "Read the group", "GROUP"),
            permission("read_user", "user", "User", "user", "User", "Read the user profile", "USER")));

    private static Permission permission(String name, String category, String categoryName, String resource,
            String resourceName, String description, String boundary) {
        return new Permission(name, name.substring(0, name.indexOf('_')), resource, resourceName,
                resourceName + " resources", category, categoryName, description, Set.of(boundary));
    }

    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final MutableClock clock = new MutableClock(START);
    private final FakeProvider provider = new FakeProvider();
    private final FakeSecrets secrets = new FakeSecrets();
    private final FakeStore store = new FakeStore();
    private final FakeHostAccess hostAccess = new FakeHostAccess();

    private CredentialAccessService newService() {
        return new CredentialAccessService(List.of(provider), secrets, store, hostAccess, clock, false);
    }

    private static UUID requested(CredentialAccessService service, String resource, String... permissions) {
        CredentialRequestOutcome outcome = service.request(SANDBOX, SANDBOX_ID, "gitlab", resource, List.of(permissions), "need it", 8);
        assertNull(outcome.alreadyHeld());
        return outcome.request().id();
    }

    // ---- S3: approval = rotation -------------------------------------------------------------

    @Test
    void firstApprovalMintsAttachesPersistsAndAllowsTheHost() {
        CredentialAccessService service = newService();
        UUID id = requested(service, "acme/shop", "read_project");

        CredentialRequestView view = service.approve(id, null, null, "fabian");

        assertEquals(List.of(
                "mint goversbx-sandbox-1-1 " + Scope.of(SHOP, List.of("read_project")).entries(),
                "save [] pending [100]",
                "attach sandbox-1 gitlab.com GITLAB_TOKEN " + PLACEHOLDER,
                "save [100/1/ACTIVE]",
                "allow sandbox-1 gitlab.com credential request " + id), calls,
                "the new token id is saved before it goes anywhere");
        assertEquals(List.of("glpat-value-100"), secrets.values);
        assertEquals(CredentialRequestStatus.APPROVED, view.status());
        assertEquals(List.of("read_project"), view.granted());
        // default expiry: the requested 8 hours from the request's creation
        assertEquals(START.plus(Duration.ofHours(8)), view.grantedExpiresAt());
        assertEquals(START.plus(Duration.ofHours(8)), provider.mintedExpiries.get(0));
        CredentialView held = service.credentialsOf(SANDBOX, SANDBOX_ID).get(0);
        assertEquals(1, held.generation());
        assertEquals(100, held.tokenId());
        assertEquals("active", held.state());
        assertEquals(PLACEHOLDER, held.placeholder());
        assertEquals(List.of(new ScopeEntryView(
                new run.fabian.daemon.credentialaccess.api.ResourceView("acme/shop", "project", 1, "https://gitlab.com/acme/shop"),
                List.of("read_project"))), held.scope());
        assertEquals(API_URL, held.apiUrl());
        assertEquals(API_URL, service.providers().get(0).apiUrl());
    }

    @Test
    void secondApprovalRotatesInOrderMintAttachSaveRevokePrevious() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(service, "acme/shop", "push_code");
        calls.clear();

        service.approve(second, null, null, "fabian");

        assertEquals(List.of(
                "mint goversbx-sandbox-1-2 " + Scope.of(SHOP, List.of("push_code", "read_project")).entries(),
                "save [100/1/ACTIVE] pending [101]",
                "attach sandbox-1 gitlab.com GITLAB_TOKEN " + PLACEHOLDER,
                "save [101/2/ACTIVE] pending [100]",
                "revoke 100",
                "save [101/2/ACTIVE]"), calls, "same placeholder, previous token revoked last, host allowed only once");
        CredentialView held = service.credentialsOf(SANDBOX, SANDBOX_ID).get(0);
        assertEquals(2, held.generation());
        assertEquals(101, held.tokenId());
        assertEquals(List.of(new SandboxCredential(SANDBOX, SANDBOX_ID, "gitlab", "gitlab.com",
                Scope.of(SHOP, List.of("read_project", "push_code")), START.plus(Duration.ofHours(8)), 101, 2,
                CredentialState.ACTIVE)), store.saved.credentials());
        assertTrue(store.saved.pendingRevokes().isEmpty());
    }

    @Test
    void unionIsTakenAtApprovalTimeSoAnInterleavedApprovalIsNotLost() {
        CredentialAccessService service = newService();
        UUID shop = requested(service, "acme/shop", "read_project");
        UUID docs = requested(service, "acme/docs", "download_code");

        service.approve(shop, null, null, "fabian");
        service.approve(docs, null, null, "fabian");

        Scope both = Scope.of(SHOP, List.of("read_project")).plus(DOCS, List.of("download_code"));
        assertEquals(both, provider.mintedScopes.get(1));
        assertEquals(both, store.saved.credentials().get(0).scope());
    }

    @Test
    void approvesASubsetAndValidatesTheDecision() {
        CredentialAccessService service = newService();
        UUID id = requested(service, "acme/shop", "read_project", "push_code");
        Instant now = clock.instant();

        assertThrows(IllegalArgumentException.class, () -> service.approve(id, List.of("download_code"), null, "fabian"));
        assertThrows(IllegalArgumentException.class,
                () -> service.approve(id, null, now.plus(Duration.ofDays(7)).plusSeconds(1), "fabian"));
        assertThrows(IllegalArgumentException.class, () -> service.approve(id, null, now.plusSeconds(30), "fabian"));
        assertTrue(calls.isEmpty(), "nothing minted for an invalid decision");

        CredentialRequestView view = service.approve(id, List.of("read_project"), now.plus(Duration.ofHours(2)), "fabian");

        assertEquals(List.of("read_project"), view.granted());
        assertEquals(Scope.of(SHOP, List.of("read_project")), provider.mintedScopes.get(0));
        assertEquals(now.plus(Duration.ofHours(2)), provider.mintedExpiries.get(0));
        assertThrows(AlreadyDecidedException.class, () -> service.approve(id, null, null, "fabian"));
        assertThrows(AlreadyDecidedException.class, () -> service.deny(id, "fabian"));
    }

    @Test
    void defaultExpiryKeepsTheLaterCurrentExpiry() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null,
                START.plus(Duration.ofHours(48)), "fabian");
        UUID second = requested(service, "acme/shop", "push_code");

        CredentialRequestView view = service.approve(second, null, null, "fabian");

        assertEquals(START.plus(Duration.ofHours(48)), view.grantedExpiresAt());
    }

    @Test
    void alreadyHeldPermissionsAreAnsweredWithoutARequest() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project", "push_code"), null, null, "fabian");
        calls.clear();

        CredentialRequestOutcome outcome = service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("push_code"), "again", 8);

        assertNotNull(outcome.alreadyHeld());
        assertNull(outcome.request());
        assertEquals(1, service.list(null).size());
        assertTrue(calls.stream().noneMatch(call -> call.startsWith("mint")));
    }

    @Test
    void denyDecidesWithoutTouchingTheCredential() {
        CredentialAccessService service = newService();
        UUID id = requested(service, "acme/shop", "read_project");

        CredentialRequestView view = service.deny(id, "fabian");

        assertEquals(CredentialRequestStatus.DENIED, view.status());
        assertEquals(CredentialRequestStatus.DENIED, service.awaitDecision(id, Duration.ofSeconds(5)).orElseThrow().status());
        assertTrue(calls.isEmpty());
        assertTrue(service.credentialsOf(SANDBOX, SANDBOX_ID).isEmpty());
    }

    @Test
    void awaitDecisionAnswersPendingAfterTheTimeout() {
        CredentialAccessService service = newService();
        UUID id = requested(service, "acme/shop", "read_project");

        assertEquals(CredentialRequestStatus.PENDING,
                service.awaitDecision(id, Duration.ofMillis(50)).orElseThrow().status());
        assertTrue(service.awaitDecision(UUID.randomUUID(), Duration.ofMillis(50)).isEmpty());
    }

    // ---- S4: failures keep the request pending and the previous token -------------------------

    @Test
    void mintFailureAttachesNothingRevokesNothingAndKeepsTheRequestPending() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(service, "acme/shop", "push_code");
        calls.clear();
        provider.mintFailure = new ProviderException("GitLab answered 500");

        ApprovalFailedException failure = assertThrows(ApprovalFailedException.class,
                () -> service.approve(second, null, null, "fabian"));

        assertTrue(failure.getMessage().contains("GitLab answered 500"), failure.getMessage());
        assertEquals(List.of("mint goversbx-sandbox-1-2 "
                + Scope.of(SHOP, List.of("push_code", "read_project")).entries()), calls);
        CredentialRequestView pending = service.getStatus(second).orElseThrow();
        assertEquals(CredentialRequestStatus.PENDING, pending.status());
        assertEquals(failure.getMessage(), pending.failure());
        assertEquals(100, service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());
    }

    @Test
    void anInactiveMintIsRevokedAndCountsAsFailed() {
        CredentialAccessService service = newService();
        UUID id = requested(service, "acme/shop", "read_project");
        provider.mintInactive = true;

        assertThrows(ApprovalFailedException.class, () -> service.approve(id, null, null, "fabian"));

        assertEquals(List.of(
                "mint goversbx-sandbox-1-1 " + Scope.of(SHOP, List.of("read_project")).entries(),
                "save [] pending [100]",
                "revoke 100",
                "save []"), calls);
        assertEquals(CredentialRequestStatus.PENDING, service.getStatus(id).orElseThrow().status());
        assertTrue(service.credentialsOf(SANDBOX, SANDBOX_ID).isEmpty());
    }

    @Test
    void attachFailureRevokesTheNewTokenKeepsThePreviousAndAllowsARetry() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(service, "acme/shop", "push_code");
        calls.clear();
        secrets.attachFailure = new SecretOperationException("sbx secret set-custom failed (exit 1)");

        ApprovalFailedException failure = assertThrows(ApprovalFailedException.class,
                () -> service.approve(second, null, null, "fabian"));

        assertEquals(List.of(
                "mint goversbx-sandbox-1-2 " + Scope.of(SHOP, List.of("push_code", "read_project")).entries(),
                "save [100/1/ACTIVE] pending [101]",
                "attach sandbox-1 gitlab.com GITLAB_TOKEN " + PLACEHOLDER,
                "revoke 101",
                "save [100/1/ACTIVE]"), calls);
        assertFalse(failure.getMessage().contains("glpat-value"), "never a token value in the message");
        assertEquals(CredentialRequestStatus.PENDING, service.getStatus(second).orElseThrow().status());
        assertEquals(100, store.saved.credentials().get(0).tokenId());
        assertEquals(100, service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());

        secrets.attachFailure = null;
        CredentialRequestView approved = service.approve(second, null, null, "fabian");

        assertEquals(CredentialRequestStatus.APPROVED, approved.status());
        assertNull(approved.failure());
        assertEquals(102, service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());
        assertEquals("revoke 100", calls.get(calls.size() - 2));
    }

    @Test
    void aFailedRevokeOfThePreviousTokenIsSavedAndRetriedAtTheNextTick() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(service, "acme/shop", "push_code");
        provider.revokeFailure = new ProviderException("GitLab unreachable");

        service.approve(second, null, null, "fabian");
        assertEquals(List.of(new PendingRevoke("gitlab", "gitlab.com", 100)), store.saved.pendingRevokes(),
                "the failed revoke is in the store, not only in memory");
        provider.revokeFailure = null;
        calls.clear();
        service.expireDue();
        service.expireDue();

        assertEquals(List.of("revoke 100", "save [101/2/ACTIVE]"), calls);
        assertEquals(List.of(100L), provider.revoked);
        assertTrue(store.saved.pendingRevokes().isEmpty());
    }

    @Test
    void aPendingRevokeIsRetriedAfterARestart() {
        CredentialAccessService before = newService();
        before.approve(requested(before, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(before, "acme/shop", "push_code");
        provider.revokeFailure = new ProviderException("GitLab unreachable");
        before.approve(second, null, null, "fabian");
        provider.revokeFailure = null;
        calls.clear();

        CredentialAccessService after = newService();
        after.expireDue();

        assertEquals(List.of("revoke 100", "save [101/2/ACTIVE]"), calls);
        assertEquals(101, after.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());
    }

    @Test
    void aFailedFirstSaveAbortsBeforeAttachAndRevokesTheNewToken() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(service, "acme/shop", "push_code");
        calls.clear();
        store.failing = true;

        ApprovalFailedException failure = assertThrows(ApprovalFailedException.class,
                () -> service.approve(second, null, null, "fabian"));

        assertEquals(List.of(
                "mint goversbx-sandbox-1-2 " + Scope.of(SHOP, List.of("push_code", "read_project")).entries(),
                "save failed",
                "revoke 101",
                "save failed"), calls, "nothing attached");
        assertTrue(failure.getMessage().contains("saving the credentials failed"), failure.getMessage());
        assertEquals(CredentialRequestStatus.PENDING, service.getStatus(second).orElseThrow().status());
        assertEquals(100, service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());

        store.failing = false;
        calls.clear();
        service.expireDue();
        assertEquals(List.of("save [100/1/ACTIVE]"), calls, "the next tick saves again, nothing left to revoke");
    }

    @Test
    void aCrashAfterAttachBeforeTheSecondSaveRevokesTheAttachedTokenAtRestart() {
        CredentialAccessService before = newService();
        before.approve(requested(before, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(before, "acme/shop", "push_code");
        // the attach is the last thing that happens: the second save never reaches the file
        secrets.duringAttach = () -> store.failing = true;
        before.approve(second, null, null, "fabian");
        store.failing = false;
        secrets.duringAttach = null;
        calls.clear();

        CredentialAccessService after = newService();   // what the file says: token 100 held, 101 pending
        assertEquals(100, after.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());
        after.expireDue();

        assertEquals(List.of("revoke 101", "save [100/1/ACTIVE]"), calls, "fail-safe: the attached token is revoked");
    }

    @Test
    void theTickLeavesTheNewTokenOfARunningApprovalAlone() {
        CredentialAccessService service = newService();
        UUID id = requested(service, "acme/shop", "read_project");
        secrets.duringAttach = service::expireDue;

        service.approve(id, null, null, "fabian");

        assertFalse(calls.contains("revoke 100"), calls.toString());
        assertEquals(100, service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());
    }

    // ---- S5: expiry --------------------------------------------------------------------------

    @Test
    void expiryDetachesAndRevokesOnceAndLeavesFutureCredentialsAlone() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(2)), "fabian");
        CredentialRequestOutcome other = service.request("sandbox-2", "id-2", "gitlab", "acme/docs", List.of("download_code"), "x", 8);
        service.approve(other.request().id(), null, START.plus(Duration.ofHours(10)), "fabian");
        List<CredentialView> changed = new ArrayList<>();
        service.subscribe(new RecordingListener(changed));
        calls.clear();

        clock.now = START.plus(Duration.ofHours(1));
        service.expireDue();
        assertTrue(calls.isEmpty(), "nothing due yet");

        clock.now = START.plus(Duration.ofHours(2));
        service.expireDue();
        service.expireDue();

        assertEquals(List.of("detach sandbox-1 " + PLACEHOLDER, "revoke 100", "save [100/1/EXPIRED, 101/1/ACTIVE]"), calls);
        assertTrue(service.credentialsOf(SANDBOX, SANDBOX_ID).isEmpty());
        assertEquals(1, service.credentialsOf("sandbox-2", "id-2").size());
        assertEquals(1, changed.size());
        assertEquals("expired", changed.get(0).state());
    }

    @Test
    void afterARestartTheReloadedCredentialExpiresOnTime() {
        CredentialAccessService before = newService();
        before.approve(requested(before, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(2)), "fabian");
        calls.clear();

        CredentialAccessService after = newService();
        assertEquals(100, after.credentialsOf(SANDBOX, SANDBOX_ID).get(0).tokenId());
        after.expireDue();
        assertTrue(calls.isEmpty());

        clock.now = START.plus(Duration.ofHours(3));
        after.expireDue();
        after.expireDue();

        assertEquals(List.of("detach sandbox-1 " + PLACEHOLDER, "revoke 100", "save [100/1/EXPIRED]"), calls);
        assertEquals("expired", after.credentials().get(0).state());
    }

    @Test
    void aNewApprovalAfterExpiryStartsFromAnEmptyScopeWithTheNextGeneration() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(2)), "fabian");
        clock.now = START.plus(Duration.ofHours(3));
        service.expireDue();
        UUID next = requested(service, "acme/docs", "download_code");
        calls.clear();

        service.approve(next, null, null, "fabian");

        assertEquals(Scope.of(DOCS, List.of("download_code")), provider.mintedScopes.get(1));
        assertEquals(2, service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).generation());
        assertFalse(calls.contains("revoke 100"), "the expired token was revoked at expiry already");
    }

    // ---- request checks ----------------------------------------------------------------------

    @Test
    void requestsAreRefusedBeforeAHumanSeesThem() {
        CredentialAccessService service = newService();

        assertThrows(CredentialRequestRejectedException.class,
                () -> service.request(SANDBOX, SANDBOX_ID, "github", "acme/shop", List.of("read_project"), "r", 8));
        CredentialRequestRejectedException unknown = assertThrows(CredentialRequestRejectedException.class,
                () -> service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_everything"), "r", 8));
        assertTrue(unknown.getMessage().contains("list_credential_permissions"), unknown.getMessage());
        CredentialRequestRejectedException missing = assertThrows(CredentialRequestRejectedException.class,
                () -> service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/nope", List.of("read_project"), "r", 8));
        assertTrue(missing.getMessage().contains("no such project or group"), missing.getMessage());
        assertThrows(CredentialRequestRejectedException.class,
                () -> service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_user"), "r", 8));
        assertThrows(CredentialRequestRejectedException.class,
                () -> service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_group"), "r", 8));

        assertTrue(service.list(null).isEmpty());
        assertTrue(calls.isEmpty());
    }

    @Test
    void projectPermissionsAreGrantableOnAGroup() {
        CredentialAccessService service = newService();

        CredentialRequestOutcome outcome = service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme", List.of("read_project", "read_group"), "r", 500);

        assertEquals("group", outcome.request().resource().kind());
        assertEquals(168, outcome.request().requestedExpiresInHours());
    }

    @Test
    void dryRunAndAnUnusableProviderCreateNothing() {
        CredentialAccessService dryRun = new CredentialAccessService(List.of(provider), secrets, store, hostAccess, clock, true);
        CredentialsUnavailableException dry = assertThrows(CredentialsUnavailableException.class,
                () -> dryRun.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_project"), "r", 8));
        assertTrue(dry.getMessage().contains("GOVERSBX_SBX_DRY_RUN=false"));
        assertEquals(5, dryRun.searchPermissions("gitlab", "", 20).size(), "listing works in dry-run");

        provider.status = new ProviderStatus(false, "https://gitlab.com", "gitlab.com", "none", null, "glab is not logged in");
        CredentialAccessService service = newService();
        CredentialsUnavailableException unusable = assertThrows(CredentialsUnavailableException.class,
                () -> service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_project"), "r", 8));
        assertTrue(unusable.getMessage().contains("glab is not logged in"));
        assertTrue(unusable.getMessage().contains("goversbx dashboard"));
        assertTrue(service.list(null).isEmpty());
    }

    @Test
    void listingWalksTheCatalogAndNamesValidValues() {
        CredentialAccessService service = newService();

        assertEquals(List.of("project", "code", "group", "user"),
                service.categories("gitlab").stream().map(c -> c.key()).toList());
        assertEquals(List.of("repository"), service.resourceTypes("gitlab", "code").stream().map(r -> r.key()).toList());
        assertEquals(List.of("download_code", "push_code"),
                service.permissions("gitlab", "code", "repository").stream().map(p -> p.name()).toList());
        assertEquals(List.of("project", "group"),
                service.permissions("gitlab", "code", "repository").get(0).grantableOn());
        assertEquals(List.of("push_code"),
                service.searchPermissions("gitlab", "PUSH", 20).stream().map(p -> p.name()).toList());
        CredentialRequestRejectedException category = assertThrows(CredentialRequestRejectedException.class,
                () -> service.resourceTypes("gitlab", "nope"));
        assertTrue(category.getMessage().contains("project, code, group, user"), category.getMessage());
        CredentialRequestRejectedException resource = assertThrows(CredentialRequestRejectedException.class,
                () -> service.permissions("gitlab", "code", "nope"));
        assertTrue(resource.getMessage().contains("repository"), resource.getMessage());
    }

    // ---- security review fixes ---------------------------------------------------------------

    @Test
    void defaultExpiryNeverExtendsWhatTheSandboxHolds() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "push_code"), null, START.plus(Duration.ofHours(1)), "fabian");
        // asks for 168 h on something else; the held push_code must not ride along for a week
        UUID docs = service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/docs", List.of("download_code"), "docs", 168)
                .request().id();

        CredentialRequestView view = service.approve(docs, null, null, "notification");

        assertEquals(START.plus(Duration.ofHours(1)), view.grantedExpiresAt());
        assertEquals(START.plus(Duration.ofHours(1)), provider.mintedExpiries.get(1));
    }

    @Test
    void withoutADefaultThatKeepsHeldRightsTheApprovalNeedsAnExplicitExpiry() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "push_code"), null, START.plus(Duration.ofHours(1)), "fabian");
        UUID docs = requested(service, "acme/docs", "download_code");
        clock.now = START.plus(Duration.ofHours(1)).minusSeconds(30);
        calls.clear();

        assertThrows(ExpiryChoiceRequiredException.class, () -> service.approve(docs, null, null, "notification"));

        assertTrue(calls.isEmpty(), "nothing minted: " + calls);
        assertEquals(CredentialRequestStatus.PENDING, service.getStatus(docs).orElseThrow().status());
        CredentialRequestView chosen = service.approve(docs, null, clock.now.plus(Duration.ofHours(3)), "fabian");
        assertEquals(CredentialRequestStatus.APPROVED, chosen.status());
    }

    @Test
    void aCredentialPastItsExpiryIsNeitherHeldNorMergedBeforeTheTick() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(2)), "fabian");
        clock.now = START.plus(Duration.ofHours(2)).plusSeconds(10);

        CredentialRequestOutcome again = service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_project"), "r", 8);
        assertNull(again.alreadyHeld(), "an expired credential is not answered as held");
        UUID docs = requested(service, "acme/docs", "download_code");
        calls.clear();

        service.approve(docs, null, null, "fabian");

        assertEquals(Scope.of(DOCS, List.of("download_code")), provider.mintedScopes.get(1));
        assertTrue(calls.contains("revoke 100"), "the replaced token is still revoked: " + calls);
    }

    @Test
    void aCredentialFromAnotherInstanceIsNotHeldNotMergedAndNotRevokedThere() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(2)), "fabian");
        provider.switchInstance("gitlab.other.example");

        CredentialRequestOutcome again = service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_project"), "r", 8);
        assertNull(again.alreadyHeld(), "held on another instance is not held here");
        calls.clear();

        service.approve(again.request().id(), null, null, "fabian");

        assertEquals(Scope.of(SHOP, List.of("read_project")), provider.mintedScopes.get(1));
        assertEquals(START.plus(Duration.ofHours(8)), provider.mintedExpiries.get(1), "a first grant here");
        assertFalse(calls.contains("revoke 100"), "token 100 of gitlab.com is not revoked on another instance: " + calls);
        assertEquals("gitlab.other.example", service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).instanceHost());
        assertEquals("https://gitlab.other.example/api/v4", service.credentialsOf(SANDBOX, SANDBOX_ID).get(0).apiUrl());
    }

    @Test
    void expiryAfterAnInstanceSwitchDetachesButDoesNotRevokeOnTheOtherInstance() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(2)), "fabian");
        provider.switchInstance("gitlab.other.example");
        clock.now = START.plus(Duration.ofHours(3));
        calls.clear();

        service.expireDue();
        service.expireDue();

        assertEquals(List.of("detach sandbox-1 " + PLACEHOLDER, "save [100/1/EXPIRED]"), calls);
    }

    @Test
    void aPendingRevokeIsDroppedWhenTheInstanceChanged() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, null, "fabian");
        UUID second = requested(service, "acme/shop", "push_code");
        provider.revokeFailure = new ProviderException("GitLab unreachable");
        service.approve(second, null, null, "fabian");
        provider.revokeFailure = null;
        provider.switchInstance("gitlab.other.example");
        calls.clear();

        service.expireDue();

        assertEquals(List.of("save [101/2/ACTIVE]"), calls, "dropped from the store too, nothing revoked");
        assertTrue(provider.revoked.isEmpty());
        assertTrue(store.saved.pendingRevokes().isEmpty());
    }

    // ---- incarnations (security review finding 2) ----------------------------------------------

    @Test
    void aRecreatedSandboxDoesNotInheritTheCredentialOfItsNamesake() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project", "push_code"), null, null, "fabian");
        List<CredentialView> changed = new ArrayList<>();
        service.subscribe(new RecordingListener(changed));
        calls.clear();

        // the sandbox was removed and created again under its name: a new sbx ls id
        CredentialRequestOutcome outcome = service.request(SANDBOX, "id-2", "gitlab", "acme/shop",
                List.of("read_project"), "again", 8);

        assertNull(outcome.alreadyHeld(), "not answered as held: the new sandbox has no secret");
        assertNull(outcome.request().current(), "the dashboard does not show the old scope as held");
        assertEquals(List.of("revoke 100", "save [100/1/REVOKED]"), calls, "the dead sandbox's token is revoked");
        assertEquals("revoked", changed.get(0).state());
        assertTrue(service.credentialsOf(SANDBOX, "id-2").isEmpty());
        calls.clear();

        service.approve(outcome.request().id(), null, null, "fabian");

        assertEquals(Scope.of(SHOP, List.of("read_project")), provider.mintedScopes.get(1), "nothing merged");
        assertEquals(START.plus(Duration.ofHours(8)), provider.mintedExpiries.get(1), "a first grant");
        assertFalse(calls.contains("revoke 100"), "revoked once: " + calls);
        CredentialView held = service.credentialsOf(SANDBOX, "id-2").get(0);
        assertEquals(101, held.tokenId());
        assertEquals(2, held.generation());
        assertEquals("id-2", store.saved.credentials().get(0).sandboxId());
        assertTrue(service.credentialsOf(SANDBOX, SANDBOX_ID).isEmpty(), "the old incarnation holds nothing");
    }

    @Test
    void anApprovalForANewIncarnationRetiresTheOldCredentialInsteadOfMergingIt() {
        CredentialAccessService service = newService();
        UUID old = requested(service, "acme/shop", "push_code");
        UUID fresh = service.request(SANDBOX, "id-2", "gitlab", "acme/docs", List.of("download_code"), "x", 8)
                .request().id();
        service.approve(old, null, null, "fabian");
        provider.revokeFailure = new ProviderException("GitLab unreachable");
        calls.clear();

        service.approve(fresh, null, null, "fabian");

        assertEquals(Scope.of(DOCS, List.of("download_code")), provider.mintedScopes.get(1), "push_code not carried over");
        assertEquals("revoke 100", calls.get(0), "retired before the mint: " + calls);
        assertEquals(List.of(new PendingRevoke("gitlab", "gitlab.com", 100)), store.saved.pendingRevokes(),
                "its failed revoke is saved for the tick");
    }

    @Test
    void anUnknownIdOnEitherSideKeepsTheCredential() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, null, "fabian");
        calls.clear();

        assertNotNull(service.request(SANDBOX, null, "gitlab", "acme/shop", List.of("read_project"), "r", 8).alreadyHeld());
        assertEquals(1, service.credentialsOf(SANDBOX, null).size());
        assertTrue(calls.isEmpty(), calls.toString());
    }

    @Test
    void theExpiryTickSkipsASandboxWhoseLockIsBusy() throws Exception {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(1)), "fabian");
        UUID other = service.request("sandbox-2", "id-2", "gitlab", "acme/docs", List.of("download_code"), "x", 8).request().id();
        service.approve(other, null, START.plus(Duration.ofHours(1)), "fabian");
        UUID busy = requested(service, "acme/docs", "download_code");
        clock.now = START.plus(Duration.ofMinutes(50));
        java.util.concurrent.CountDownLatch inAttach = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        secrets.duringAttach = () -> {
            inAttach.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread approval = new Thread(() -> service.approve(busy, null, START.plus(Duration.ofHours(4)), "fabian"));
        approval.start();
        assertTrue(inAttach.await(5, java.util.concurrent.TimeUnit.SECONDS));
        clock.now = START.plus(Duration.ofHours(1));
        calls.clear();

        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5), service::expireDue);

        assertTrue(calls.contains("detach sandbox-2 " + PLACEHOLDER), calls.toString());
        assertFalse(calls.contains("detach sandbox-1 " + PLACEHOLDER), calls.toString());
        secrets.duringAttach = null;
        release.countDown();
        approval.join(5000);
        assertEquals(CredentialRequestStatus.APPROVED, service.getStatus(busy).orElseThrow().status());
    }

    @Test
    void theScheduledTickSurvivesAnError() {
        CredentialAccessService service = newService();
        service.approve(requested(service, "acme/shop", "read_project"), null, START.plus(Duration.ofHours(1)), "fabian");
        clock.now = START.plus(Duration.ofHours(2));
        secrets.detachError = new StackOverflowError("boom");

        org.junit.jupiter.api.Assertions.assertDoesNotThrow(service::tick);

        secrets.detachError = null;
        service.tick();
        assertEquals("expired", service.credentials().get(0).state());
    }

    @Test
    void aReasonOver1000CharactersIsRejected() {
        CredentialAccessService service = newService();

        CredentialRequestRejectedException e = assertThrows(CredentialRequestRejectedException.class,
                () -> service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_project"), "x".repeat(1001), 8));

        assertTrue(e.getMessage().contains("1000"), e.getMessage());
        assertTrue(service.list(null).isEmpty());
        assertNotNull(service.request(SANDBOX, SANDBOX_ID, "gitlab", "acme/shop", List.of("read_project"), "x".repeat(1000), 8)
                .request());
    }

    // ---- fakes -------------------------------------------------------------------------------

    private static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final class FakeProvider implements CredentialProvider {
        ProviderStatus status = new ProviderStatus(true, "https://gitlab.com", "gitlab.com", "glab", "fabian", null);
        final Map<String, ResourceRef> resources = Map.of("acme/shop", SHOP, "acme/docs", DOCS, "acme", GROUP);
        final List<Scope> mintedScopes = new CopyOnWriteArrayList<>();
        final List<Instant> mintedExpiries = new CopyOnWriteArrayList<>();
        final List<Long> revoked = new CopyOnWriteArrayList<>();
        long nextTokenId = 100;
        RuntimeException mintFailure;
        boolean mintInactive;
        RuntimeException revokeFailure;

        /** Points the provider at another instance, as a new setup or glab host would. */
        void switchInstance(String host) {
            status = new ProviderStatus(true, "https://" + host, host, "glab", "fabian", null);
        }

        @Override
        public String name() {
            return "gitlab";
        }

        @Override
        public ProviderStatus status() {
            return status;
        }

        @Override
        public String instanceHost() {
            return status.instanceHost();
        }

        @Override
        public String apiUrl() {
            return status.url() + "/api/v4";
        }

        @Override
        public ProviderStatus configure(String url, String tokenCommand) {
            return status;
        }

        @Override
        public PermissionCatalog catalog() {
            return CATALOG;
        }

        @Override
        public ResourceRef describe(String path) {
            ResourceRef resource = resources.get(path);
            if (resource == null) {
                throw new ResourceNotFoundException(path);
            }
            return resource;
        }

        @Override
        public MintedToken mint(Scope scope, Instant expiresAt, String tokenName) {
            calls.add("mint " + tokenName + " " + scope.entries());
            if (mintFailure != null) {
                throw mintFailure;
            }
            mintedScopes.add(scope);
            mintedExpiries.add(expiresAt);
            long id = nextTokenId++;
            return new MintedToken(id, "glpat-value-" + id, !mintInactive);
        }

        @Override
        public void revoke(long tokenId) {
            calls.add("revoke " + tokenId);
            if (revokeFailure != null) {
                throw revokeFailure;
            }
            revoked.add(tokenId);
        }
    }

    private final class FakeSecrets implements SandboxSecretPort {
        final List<String> values = new CopyOnWriteArrayList<>();
        RuntimeException attachFailure;
        Error detachError;
        volatile Runnable duringAttach;

        @Override
        public void attach(String sandbox, String host, String envVar, String placeholder, String value) {
            calls.add("attach " + sandbox + " " + host + " " + envVar + " " + placeholder);
            Runnable hook = duringAttach;
            if (hook != null) {
                hook.run();
            }
            if (attachFailure != null) {
                throw attachFailure;
            }
            values.add(value);
        }

        @Override
        public void detach(String sandbox, String placeholder) {
            calls.add("detach " + sandbox + " " + placeholder);
            if (detachError != null) {
                throw detachError;
            }
        }
    }

    private final class FakeStore implements CredentialStore {
        Saved saved = Saved.empty();
        /** Every save fails (like a full disk) while set. */
        volatile boolean failing;

        @Override
        public Saved load() {
            return saved;
        }

        @Override
        public void save(Saved state) {
            if (failing) {
                calls.add("save failed");
                throw new CredentialStoreException("could not save the credentials (disk full)", null);
            }
            saved = state;
            List<Long> pending = state.pendingRevokes().stream().map(PendingRevoke::tokenId).toList();
            calls.add("save " + state.credentials().stream()
                    .map(c -> c.tokenId() + "/" + c.generation() + "/" + c.state())
                    .toList() + (pending.isEmpty() ? "" : " pending " + pending));
        }
    }

    private final class FakeHostAccess implements HostAccessPort {
        @Override
        public void allow(String sandbox, String host, String reason) {
            calls.add("allow " + sandbox + " " + host + " " + reason);
        }
    }

    private record RecordingListener(List<CredentialView> changed)
            implements run.fabian.daemon.credentialaccess.api.CredentialAccessListener {
        @Override
        public void requestCreated(CredentialRequestView request) {
        }

        @Override
        public void requestDecided(CredentialRequestView request) {
        }

        @Override
        public void credentialChanged(CredentialView credential) {
            changed.add(credential);
        }
    }
}
