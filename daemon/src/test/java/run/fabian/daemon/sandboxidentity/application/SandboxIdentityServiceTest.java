package run.fabian.daemon.sandboxidentity.application;

import org.junit.jupiter.api.Test;
import run.fabian.daemon.sandboxidentity.api.SandboxProblem;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;
import run.fabian.daemon.sandboxidentity.api.SetupReport;
import run.fabian.daemon.sandboxidentity.application.port.SandboxRegistrationStore;
import run.fabian.daemon.sandboxidentity.application.port.SandboxRegistrationStore.RegistrationState;
import run.fabian.daemon.sandboxidentity.application.port.SbxMcpGatewayPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort.RunningSandbox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SandboxIdentityServiceTest {

    private record Attach(String sandboxName, String token) {
    }

    /** sbx's gateway as far as the service sees it: static sandboxes with nothing attached unless told otherwise. */
    private static final class FakeGateway implements SbxMcpGatewayPort {
        final List<Attach> attached = new ArrayList<>();
        final List<String> removed = new ArrayList<>();
        final Map<String, McpState> states = new HashMap<>();
        final Set<String> uninspectable = new java.util.HashSet<>();
        Result attachResult = new Result(true, "ok");

        FakeGateway dynamic(String sandbox) {
            states.put(sandbox, new McpState("dynamic", List.of()));
            return this;
        }

        FakeGateway holds(String sandbox, String mode, String... servers) {
            states.put(sandbox, new McpState(mode, List.of(servers)));
            return this;
        }

        @Override
        public Result attach(String sandboxName, String token) {
            attached.add(new Attach(sandboxName, token));
            return attachResult;
        }

        @Override
        public Optional<McpState> inspect(String sandboxName) {
            if (uninspectable.contains(sandboxName)) {
                return Optional.empty();
            }
            return Optional.of(states.getOrDefault(sandboxName, new McpState("static", List.of("goversbx"))));
        }

        @Override
        public void remove(String sandboxName) {
            removed.add(sandboxName);
        }

        List<String> attachedNames() {
            return attached.stream().map(Attach::sandboxName).toList();
        }
    }

    /** The simplest durable store: what the last save said. Stands in for the file in the state dir. */
    private static final class MemoryStore implements SandboxRegistrationStore {
        RegistrationState saved = RegistrationState.empty();
        int saves;

        @Override
        public RegistrationState load() {
            return saved;
        }

        @Override
        public void save(RegistrationState state) {
            saved = state;
            saves++;
        }
    }

    /** `sbx ls` with a list a test can swap; every listed sandbox is running. */
    private static final class Listing implements SbxSandboxListPort {
        final AtomicReference<List<RunningSandbox>> sandboxes = new AtomicReference<>(List.of());
        boolean failing;

        @Override
        public List<RunningSandbox> listRunningSandboxes() {
            return failing ? List.of() : sandboxes.get();
        }

        @Override
        public Optional<List<RunningSandbox>> listAllSandboxes() {
            return failing ? Optional.empty() : Optional.of(sandboxes.get());
        }
    }

    private static Listing listing(String... names) {
        Listing listing = new Listing();
        listing.sandboxes.set(java.util.Arrays.stream(names).map(name -> new RunningSandbox(name, "id-of-" + name)).toList());
        return listing;
    }

    private static SandboxIdentityService withStore(SbxMcpGatewayPort gateway, SbxSandboxListPort listing, MemoryStore store) {
        return new SandboxIdentityService(gateway, listing, store, Pattern.compile(".*"));
    }

    // --- S1/S2: registration and resolution ---------------------------------------------------

    @Test
    void registersWithASecretTokenThatResolvesBackToTheSandbox() {
        FakeGateway gateway = new FakeGateway();
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing());

        SandboxRegistrationResult result = service.register("sandbox-1");

        assertEquals("sandbox-1", result.sandboxName());
        assertTrue(result.applied());
        Attach attach = gateway.attached.get(0);
        assertEquals("sandbox-1", attach.sandboxName());
        // The identity is a secret token, not the sandbox name (F1): a value a sandbox could supply
        // itself must never resolve to an identity.
        assertNotEquals("sandbox-1", attach.token());
        assertTrue(attach.token().startsWith("gvsbx-"), attach.token());
        assertEquals(Optional.of(new SandboxRef("sandbox-1", null)), service.resolveSandbox(attach.token()));
    }

    @Test
    void surfacesFailureFromThePort() {
        FakeGateway gateway = new FakeGateway();
        gateway.attachResult = new SbxMcpGatewayPort.Result(false, "sbx: command not found");
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing());

        SandboxRegistrationResult result = service.register("sandbox-1");

        assertFalse(result.applied());
        assertEquals("sbx: command not found", result.output());
        assertEquals(List.of("not-served"), service.problems().stream().map(SandboxProblem::kind).toList());
    }

    @Test
    void resolvesOnlyMintedTokensNotNamesOrGuesses() {
        FakeGateway gateway = new FakeGateway();
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing());

        service.register("real-sandbox");

        assertEquals(Optional.of(new SandboxRef("real-sandbox", null)), service.resolveSandbox(gateway.attached.get(0).token()));
        // The sandbox's own name, supplied by hand, does not resolve - the forgery F1 closes.
        assertEquals(Optional.empty(), service.resolveSandbox("real-sandbox"));
        assertEquals(Optional.empty(), service.resolveSandbox("goversbx-real-sandbox"));
        assertEquals(Optional.empty(), service.resolveSandbox("unknown-sandbox"));
        assertEquals(Optional.empty(), service.resolveSandbox(null));
    }

    @Test
    void registersEveryRunningSandboxNotYetRegisteredAndReportsCounts() {
        FakeGateway gateway = new FakeGateway();
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing("sandbox-a", "sandbox-b"));

        assertEquals(new SetupReport(2, 0, 0), service.registerAnyUnregisteredSandboxes());
        assertEquals(List.of("sandbox-a", "sandbox-b"), gateway.attachedNames());
        // A second pass registers nothing again.
        assertEquals(new SetupReport(0, 2, 0), service.registerAnyUnregisteredSandboxes());
        assertEquals(2, gateway.attached.size());
    }

    @Test
    void onlyRegistersSandboxesMatchingThePattern() {
        FakeGateway gateway = new FakeGateway();
        SandboxIdentityService service = new SandboxIdentityService(
                gateway, listing("goversbx-e2e-1", "claude-goversbx", "goversbx-e2e-1-b"),
                new MemoryStore(), Pattern.compile("goversbx-e2e-1(-b)?"));

        service.registerAnyUnregisteredSandboxes();

        assertEquals(List.of("goversbx-e2e-1", "goversbx-e2e-1-b"), gateway.attachedNames());
    }

    @Test
    void reRegistersASandboxRecreatedUnderTheSameNameAndDropsTheOldToken() {
        FakeGateway gateway = new FakeGateway();
        Listing listing = new Listing();
        listing.sandboxes.set(List.of(new RunningSandbox("test-goversbx", "first-id")));
        MemoryStore store = new MemoryStore();
        SandboxIdentityService service = withStore(gateway, listing, store);

        service.registerAnyUnregisteredSandboxes();
        listing.sandboxes.set(List.of(new RunningSandbox("test-goversbx", "second-id")));
        service.registerAnyUnregisteredSandboxes();
        service.registerAnyUnregisteredSandboxes();

        assertEquals(List.of("test-goversbx", "test-goversbx"), gateway.attachedNames());
        // The header secret was replaced: only the newer token is an identity now.
        assertEquals(Optional.empty(), service.resolveSandbox(gateway.attached.get(0).token()));
        assertEquals(Optional.of(new SandboxRef("test-goversbx", "second-id")),
                service.resolveSandbox(gateway.attached.get(1).token()));
        assertEquals(Set.of("test-goversbx@second-id"), store.saved.registeredIncarnations());
    }

    @Test
    void retriesRegistrationNextTimeIfItFailed() {
        FakeGateway gateway = new FakeGateway();
        gateway.attachResult = new SbxMcpGatewayPort.Result(false, "sbx temporarily unavailable");
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing("sandbox-a"));

        assertEquals(new SetupReport(0, 0, 1), service.registerAnyUnregisteredSandboxes());
        service.registerAnyUnregisteredSandboxes();

        assertEquals(2, gateway.attached.size());
    }

    // --- S3: static guard ---------------------------------------------------------------------

    @Test
    void aDynamicSandboxIsNotRegisteredAndTheAnswerNamesReasonAndFix() {
        FakeGateway gateway = new FakeGateway().dynamic("dyn");
        MemoryStore store = new MemoryStore();
        SandboxIdentityService service = withStore(gateway, listing("dyn", "stat"), store);

        SandboxRegistrationResult result = service.register("dyn");

        assertFalse(result.applied());
        assertTrue(result.output().contains("dynamic MCP mode"), result.output());
        assertTrue(result.output().contains("sbx rm dyn"), result.output());
        assertTrue(result.output().contains("goversbx run"), result.output());
        assertTrue(gateway.attached.isEmpty(), "no sbx write for a dynamic sandbox");
        assertEquals(0, store.saves);

        // The reactive pass serves the static one and counts the dynamic one.
        assertEquals(new SetupReport(1, 0, 1), service.registerAnyUnregisteredSandboxes());
        assertEquals(List.of("stat"), gateway.attachedNames());
        assertEquals(List.of("dyn"), service.problems().stream().map(SandboxProblem::sandbox).toList());
    }

    @Test
    void aSandboxSbxCannotInspectIsNotRegistered() {
        FakeGateway gateway = new FakeGateway();
        gateway.uninspectable.add("odd");
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing("odd"));

        assertFalse(service.register("odd").applied());
        assertTrue(gateway.attached.isEmpty());
    }

    @Test
    void aRegisteredSandboxFoundDynamicLaterIsRefused() {
        FakeGateway gateway = new FakeGateway();
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing("sb"));
        service.registerAnyUnregisteredSandboxes();
        SandboxRef sandbox = service.resolveSandbox(gateway.attached.get(0).token()).orElseThrow();
        assertEquals(Optional.empty(), service.refusalFor(sandbox));

        gateway.dynamic("sb");

        assertTrue(service.refusalFor(sandbox).orElseThrow().contains("dynamic MCP mode"));
    }

    // --- S4: foreign attachment ---------------------------------------------------------------

    @Test
    void aRegistrationAttachedToAnotherSandboxIsRefusedAndShownUntilItIsDetached() {
        FakeGateway gateway = new FakeGateway();
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing("victim", "thief", "bystander"));
        service.register("victim");
        SandboxRef victim = service.resolveSandbox(gateway.attached.get(0).token()).orElseThrow();
        assertEquals(Optional.empty(), service.refusalFor(victim));
        assertTrue(service.problems().isEmpty());

        gateway.holds("thief", "dynamic", "goversbx-victim");

        String refusal = service.refusalFor(victim).orElseThrow();
        assertTrue(refusal.startsWith("Refused"), refusal);
        assertFalse(refusal.contains("thief"), "a sandbox is not told the names of others: " + refusal);
        SandboxProblem problem = service.problems().get(0);
        assertEquals("foreign-attachment", problem.kind());
        assertEquals("victim", problem.sandbox());
        assertEquals("thief", problem.holder());
        assertEquals("sbx mcp unload goversbx-victim --sandbox thief", problem.fix());

        gateway.holds("thief", "dynamic");

        assertEquals(Optional.empty(), service.refusalFor(victim));
        assertTrue(service.problems().isEmpty());
    }

    @Test
    void anotherSandboxHoldingItsOwnRegistrationIsNoForeignAttachment() {
        FakeGateway gateway = new FakeGateway().holds("other", "static", "goversbx", "goversbx-other");
        SandboxIdentityService service = new SandboxIdentityService(gateway, listing("mine", "other"));

        assertEquals(Optional.empty(), service.refusalFor(new SandboxRef("mine", "id-of-mine")));
    }

    // --- S6: cleanup --------------------------------------------------------------------------

    @Test
    void aRemovedSandboxLosesRegistrationTokenAndWhatItLeftInSbx() {
        FakeGateway gateway = new FakeGateway();
        Listing listing = listing("gone", "stays");
        MemoryStore store = new MemoryStore();
        SandboxIdentityService service = withStore(gateway, listing, store);
        service.registerAnyUnregisteredSandboxes();
        String goneToken = gateway.attached.get(0).token();
        String staysToken = gateway.attached.get(1).token();

        service.removeRegistrationsOfRemovedSandboxes();
        assertTrue(gateway.removed.isEmpty(), "nothing is removed while every sandbox exists");

        listing.sandboxes.set(List.of(new RunningSandbox("stays", "id-of-stays")));
        service.removeRegistrationsOfRemovedSandboxes();

        assertEquals(List.of("gone"), gateway.removed);
        assertEquals(Optional.empty(), service.resolveSandbox(goneToken));
        assertTrue(service.resolveSandbox(staysToken).isPresent());
        assertEquals(Set.of("stays@id-of-stays"), store.saved.registeredIncarnations());
        assertEquals(Map.of(staysToken, "stays"), store.saved.tokenToName());
    }

    @Test
    void aSandboxCreatedAgainUnderTheNameKeepsTheRegistrationNameAndGetsANewToken() {
        FakeGateway gateway = new FakeGateway();
        Listing listing = new Listing();
        listing.sandboxes.set(List.of(new RunningSandbox("sb", "first-id")));
        SandboxIdentityService service = withStore(gateway, listing, new MemoryStore());
        service.registerAnyUnregisteredSandboxes();
        String firstToken = gateway.attached.get(0).token();

        listing.sandboxes.set(List.of(new RunningSandbox("sb", "second-id")));
        service.removeRegistrationsOfRemovedSandboxes();

        // goversbx-sb belongs to the new incarnation from its registration on: it is not removed.
        assertTrue(gateway.removed.isEmpty());
        assertEquals(Optional.empty(), service.resolveSandbox(firstToken));
        service.registerAnyUnregisteredSandboxes();
        assertNotEquals(firstToken, gateway.attached.get(1).token());
        assertEquals(Optional.of(new SandboxRef("sb", "second-id")), service.resolveSandbox(gateway.attached.get(1).token()));
    }

    @Test
    void aFailingLsRemovesNothing() {
        FakeGateway gateway = new FakeGateway();
        Listing listing = listing("sb");
        SandboxIdentityService service = withStore(gateway, listing, new MemoryStore());
        service.registerAnyUnregisteredSandboxes();

        listing.failing = true;
        service.removeRegistrationsOfRemovedSandboxes();

        assertTrue(gateway.removed.isEmpty());
        assertTrue(service.resolveSandbox(gateway.attached.get(0).token()).isPresent());
    }

    // --- S9: durability -----------------------------------------------------------------------

    @Test
    void registrationsSurviveARestartThroughTheStore() {
        FakeGateway gateway = new FakeGateway();
        MemoryStore store = new MemoryStore();

        withStore(gateway, listing("durable"), store).registerAnyUnregisteredSandboxes();
        String token = gateway.attached.get(0).token();
        assertEquals(Set.of("durable@id-of-durable"), store.saved.registeredIncarnations());
        assertEquals(Map.of(token, "durable"), store.saved.tokenToName());

        // "Daemon restart": a new service instance over the same store, nothing else carried over.
        SandboxIdentityService secondRun = withStore(gateway, listing("durable"), store);

        assertEquals(Optional.of(new SandboxRef("durable", "id-of-durable")), secondRun.resolveSandbox(token));
        assertEquals(new SetupReport(0, 1, 0), secondRun.registerAnyUnregisteredSandboxes());
        assertEquals(1, gateway.attached.size());
    }

    @Test
    void explicitRegistrationIsPersistedToo() {
        MemoryStore store = new MemoryStore();

        withStore(new FakeGateway(), listing(), store).register("pre-warmed");

        assertEquals(1, store.saves);
        assertEquals(List.of("pre-warmed"), List.copyOf(store.saved.tokenToName().values()));
        assertTrue(store.saved.tokenToId().isEmpty());                // sbx ls does not list it: id unknown
        assertTrue(store.saved.registeredIncarnations().isEmpty());
    }

    @Test
    void explicitRegistrationLooksTheIdUpSoTheTokenNamesTheIncarnation() {
        FakeGateway gateway = new FakeGateway();
        MemoryStore store = new MemoryStore();
        SandboxIdentityService service = withStore(gateway, listing("pre-warmed"), store);

        service.register("pre-warmed");
        String token = gateway.attached.get(0).token();

        assertEquals(Optional.of(new SandboxRef("pre-warmed", "id-of-pre-warmed")), service.resolveSandbox(token));
        assertEquals(Map.of(token, "id-of-pre-warmed"), store.saved.tokenToId());
        assertEquals(Set.of("pre-warmed@id-of-pre-warmed"), store.saved.registeredIncarnations());
        // the incarnation counts as registered: the reactive pass does not register it again
        service.registerAnyUnregisteredSandboxes();
        assertEquals(1, gateway.attached.size());
        // and the id survives a restart
        assertEquals(Optional.of(new SandboxRef("pre-warmed", "id-of-pre-warmed")),
                withStore(gateway, listing("pre-warmed"), store).resolveSandbox(token));
    }

    @Test
    void aFailedRegistrationIsNotPersisted() {
        FakeGateway gateway = new FakeGateway();
        gateway.attachResult = new SbxMcpGatewayPort.Result(false, "sbx down");
        MemoryStore store = new MemoryStore();

        SandboxIdentityService service = withStore(gateway, listing("sandbox-a"), store);
        service.registerAnyUnregisteredSandboxes();
        service.register("by-hand");

        assertEquals(0, store.saves);
        assertEquals(RegistrationState.empty(), store.saved);
    }

    @Test
    void aLostStoreFallsBackToReRegistration() {
        FakeGateway gateway = new FakeGateway();
        withStore(gateway, listing("sb"), new MemoryStore()).registerAnyUnregisteredSandboxes();
        String staleToken = gateway.attached.get(0).token();

        // The state file is gone: the stale token doesn't resolve, one re-registration replaces the
        // header secret and loads the registration again, which makes the gateway use the new token.
        SandboxIdentityService restarted = withStore(gateway, listing("sb"), new MemoryStore());
        assertFalse(restarted.resolveSandbox(staleToken).isPresent());
        restarted.registerAnyUnregisteredSandboxes();
        assertEquals(2, gateway.attached.size());
        assertEquals(Optional.of(new SandboxRef("sb", "id-of-sb")), restarted.resolveSandbox(gateway.attached.get(1).token()));
    }
}
