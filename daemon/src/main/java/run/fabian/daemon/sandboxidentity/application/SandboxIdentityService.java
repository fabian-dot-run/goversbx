package run.fabian.daemon.sandboxidentity.application;

import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxProblem;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;
import run.fabian.daemon.sandboxidentity.api.SetupReport;
import run.fabian.daemon.sandboxidentity.application.port.SandboxRegistrationStore;
import run.fabian.daemon.sandboxidentity.application.port.SandboxRegistrationStore.RegistrationState;
import run.fabian.daemon.sandboxidentity.application.port.SbxMcpGatewayPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxMcpGatewayPort.McpState;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort.RunningSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Gives each sandbox its own registration in the sbx MCP gateway (epic 0006) and resolves the
 * identity token a call carries back to its sandbox.
 *
 * <p><strong>The identity is a per-sandbox secret token, not the sandbox name.</strong> The daemon
 * mints a random token per sandbox, stores it as the header secret of the registration
 * {@code goversbx-<sandbox>} and loads that registration into the sandbox. The gateway calls the
 * daemon from the host and adds the header there; a sandbox never sees its token. A value a sandbox
 * could supply itself - a name, a guess - never resolves ({@link #resolveSandbox(String)}).
 *
 * <p><strong>Only sandboxes in static MCP mode are served.</strong> Registrations are host-global,
 * and in dynamic mode an agent can attach any of them - another sandbox's too - and act in its
 * name. A static sandbox has no means to attach anything. What remains is a dynamic sandbox
 * elsewhere on the machine attaching a registration: {@link #refusalFor(SandboxRef)} looks for
 * that on every call and refuses while it lasts.
 *
 * <p>Registration is driven reactively by {@link #registerAnyUnregisteredSandboxes()} (the setup
 * tool, and any call whose token does not resolve) and proactively by {@link #register(String)}
 * (the admin endpoint, used by the launcher).
 *
 * <p><strong>Registrations are durable</strong> ({@link SandboxRegistrationStore}): the registration
 * in sbx outlives the daemon, so the daemon's knowledge of it must too. If the saved state is lost
 * anyway, a stale token does not resolve, which triggers one re-registration: a fresh token replaces
 * the header secret and the repeated load makes the gateway connect with it, so the retry works.
 *
 * <p>When a registered incarnation is gone from {@code sbx ls}, {@link #removeRegistrationsOfRemovedSandboxes()}
 * forgets it and removes what it left behind in sbx.
 */
public final class SandboxIdentityService implements SandboxIdentityApi {

    private static final Logger log = LoggerFactory.getLogger(SandboxIdentityService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Keeps nothing: for callers (tests, the convenience constructor) that don't need durability. */
    private static final SandboxRegistrationStore NO_STORE = new SandboxRegistrationStore() {
        @Override
        public RegistrationState load() {
            return RegistrationState.empty();
        }

        @Override
        public void save(RegistrationState state) {
        }
    };

    private final SbxMcpGatewayPort gateway;
    private final SbxSandboxListPort listPort;
    private final SandboxRegistrationStore store;
    private final Pattern sandboxNamePattern;
    /**
     * Sandbox incarnations ({@code name@id} from {@code sbx ls}) that carry a registration made by
     * this daemon (any of its runs - restored from the store). Keyed by id, not just name: a sandbox
     * created again under the same name is a different sandbox and gets a fresh token.
     */
    private final Set<String> registered = ConcurrentHashMap.newKeySet();
    /**
     * Identity tokens &rarr; the sandbox incarnation each was minted for. One token per sandbox name:
     * a re-registration replaces the header secret, so the older token is dropped here too.
     */
    private final Map<String, SandboxRef> tokens = new ConcurrentHashMap<>();
    /** What the human has to fix, by sandbox name; replaced or cleared whenever that sandbox is looked at again. */
    private final Map<String, SandboxProblem> problems = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean registrationRequested = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "sandbox-registration");
        thread.setDaemon(true);
        return thread;
    });

    public SandboxIdentityService(SbxMcpGatewayPort gateway, SbxSandboxListPort listPort) {
        this(gateway, listPort, NO_STORE, Pattern.compile(".*"));
    }

    /**
     * @param store where registrations survive a daemon restart; its saved state is loaded here
     * @param sandboxNamePattern only running sandboxes whose full name matches are registered by
     *     {@link #registerAnyUnregisteredSandboxes()} - lets a test run (or a shared host) avoid
     *     touching unrelated sandboxes. Explicit {@link #register(String)} calls are not filtered.
     */
    public SandboxIdentityService(SbxMcpGatewayPort gateway, SbxSandboxListPort listPort,
            SandboxRegistrationStore store, Pattern sandboxNamePattern) {
        this.gateway = gateway;
        this.listPort = listPort;
        this.store = store;
        this.sandboxNamePattern = sandboxNamePattern;
        RegistrationState saved = store.load();
        registered.addAll(saved.registeredIncarnations());
        saved.tokenToName().forEach((token, name) -> tokens.put(token, new SandboxRef(name, saved.tokenToId().get(token))));
        if (!saved.registeredIncarnations().isEmpty() || !saved.tokenToName().isEmpty()) {
            log.info("Restored {} sandbox registration(s) and {} identity token(s) from the previous run",
                    saved.registeredIncarnations().size(), saved.tokenToName().size());
        }
    }

    @Override
    public Optional<SandboxRef> resolveSandbox(String identityHeaderValue) {
        if (identityHeaderValue == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(tokens.get(identityHeaderValue));
    }

    /**
     * Costs one {@code sbx inspect} for the sandbox itself, one {@code sbx ls} and one
     * {@code sbx inspect} per other running sandbox; tool calls are human-paced. A sandbox sbx
     * cannot inspect right now is passed over (logged): only the host can make sbx fail.
     */
    @Override
    public Optional<String> refusalFor(SandboxRef sandbox) {
        String name = sandbox.name();
        Optional<McpState> own = gateway.inspect(name);
        if (own.isPresent() && !own.get().isStatic()) {
            problems.put(name, notServed(name, dynamicModeReason(name), "sbx rm " + name));
            return Optional.of(dynamicModeReason(name));
        }
        String registration = SbxMcpGatewayPort.registrationName(name);
        for (RunningSandbox other : listPort.listRunningSandboxes()) {
            if (other.name().equals(name)) {
                continue;
            }
            Optional<McpState> state = gateway.inspect(other.name());
            if (state.isPresent() && state.get().servers().contains(registration)) {
                String fix = "sbx mcp unload " + registration + " --sandbox " + other.name();
                log.warn("Refusing a call in the name of sandbox={}: its registration {} is attached to sandbox={} (fix: {})",
                        name, registration, other.name(), fix);
                problems.put(name, new SandboxProblem("foreign-attachment", name, other.name(),
                        "The goversbx registration of sandbox '" + name + "' is attached to sandbox '" + other.name()
                                + "', which can therefore act in its name. Requests of '" + name + "' are refused until it is detached.",
                        fix));
                return Optional.of("Refused: this sandbox's goversbx registration is attached to another sandbox on the host, "
                        + "which could act in this sandbox's name. Nothing was requested or changed. Tell the user to open the "
                        + "goversbx dashboard on the host: it shows which sandbox holds the registration and the command that "
                        + "detaches it. Do not retry before the user has done that.");
            }
        }
        problems.remove(name);
        return Optional.empty();
    }

    @Override
    public synchronized SetupReport registerAnyUnregisteredSandboxes() {
        int registeredNow = 0;
        int alreadyRegistered = 0;
        int notServed = 0;
        for (RunningSandbox sandbox : listPort.listRunningSandboxes()) {
            if (!sandboxNamePattern.matcher(sandbox.name()).matches()) {
                continue;
            }
            String key = sandbox.name() + "@" + sandbox.id();
            if (registered.contains(key)) {
                alreadyRegistered++;
                continue;
            }
            SandboxRegistrationResult result = register(sandbox.name(), sandbox.id(), key);
            if (result.applied()) {
                registeredNow++;
            } else {
                notServed++;
                log.warn("Sandbox {} is not served: {}", sandbox.name(), result.output());
            }
        }
        return new SetupReport(registeredNow, alreadyRegistered, notServed);
    }

    /** One pass at a time on its own thread; a request that arrives while one is queued adds nothing. */
    @Override
    public void requestRegistration() {
        if (registrationRequested.compareAndSet(false, true)) {
            background.execute(() -> {
                registrationRequested.set(false);
                try {
                    registerAnyUnregisteredSandboxes();
                } catch (RuntimeException e) {
                    log.warn("Registration pass failed", e);
                }
            });
        }
    }

    /**
     * The admin endpoint's registration by name: looks the sandbox's id up in {@code sbx ls} (stopped
     * ones too - this runs right after {@code sbx env create}), so its token resolves to that
     * incarnation, which then counts as registered. Without an id the token resolves with an unknown
     * one, and the next reactive pass may register once more, which is harmless.
     */
    public SandboxRegistrationResult register(String sandboxName) {
        String id = listPort.idOf(sandboxName).orElse(null);
        return register(sandboxName, id, id == null ? null : sandboxName + "@" + id);
    }

    /**
     * Refuses a sandbox that is not in static MCP mode before anything is written to sbx. Otherwise
     * mints a fresh token, attaches the sandbox's registration with it and - on success - records
     * (and persists) the token and the incarnation key when there is one.
     */
    private synchronized SandboxRegistrationResult register(String sandboxName, String sandboxId, String incarnationKey) {
        Optional<McpState> state = gateway.inspect(sandboxName);
        if (state.isEmpty()) {
            String reason = "Could not read the MCP mode of sandbox '" + sandboxName
                    + "' (sbx inspect failed - see the goversbx daemon log). Nothing was registered.";
            problems.put(sandboxName, notServed(sandboxName, reason, "sbx inspect " + sandboxName));
            return new SandboxRegistrationResult(sandboxName, false, reason);
        }
        if (!state.get().isStatic()) {
            String reason = dynamicModeReason(sandboxName);
            problems.put(sandboxName, notServed(sandboxName, reason, "sbx rm " + sandboxName));
            return new SandboxRegistrationResult(sandboxName, false, reason);
        }
        String token = newToken();
        SbxMcpGatewayPort.Result result = gateway.attach(sandboxName, token);
        if (!result.applied()) {
            problems.put(sandboxName, notServed(sandboxName,
                    "Registering sandbox '" + sandboxName + "' with the sbx MCP gateway failed: " + result.output(),
                    "sbx mcp ls"));
            return new SandboxRegistrationResult(sandboxName, false, result.output());
        }
        tokens.values().removeIf(sandbox -> sandbox.name().equals(sandboxName));
        tokens.put(token, new SandboxRef(sandboxName, sandboxId));
        if (incarnationKey != null) {
            registered.removeIf(key -> key.startsWith(sandboxName + "@"));
            registered.add(incarnationKey);
        }
        problems.remove(sandboxName);
        persist();
        return new SandboxRegistrationResult(sandboxName, true, result.output());
    }

    /**
     * Forgets every registered incarnation {@code sbx ls} no longer lists and removes its registration
     * and header secret from sbx - unless a sandbox of that name exists again: that one owns
     * {@code goversbx-<name>} now (or will, at its registration). Does nothing when nothing is
     * registered, and nothing when {@code sbx ls} fails. Runs at startup and on a timer; never throws.
     */
    public synchronized void removeRegistrationsOfRemovedSandboxes() {
        if (registered.isEmpty()) {
            return;
        }
        try {
            Optional<List<RunningSandbox>> listed = listPort.listAllSandboxes();
            if (listed.isEmpty()) {
                return;
            }
            Set<String> present = listed.get().stream().map(s -> s.name() + "@" + s.id()).collect(Collectors.toSet());
            Set<String> presentNames = listed.get().stream().map(RunningSandbox::name).collect(Collectors.toSet());
            List<String> gone = registered.stream().filter(key -> !present.contains(key)).toList();
            if (gone.isEmpty()) {
                return;
            }
            for (String key : new ArrayList<>(gone)) {
                String name = key.substring(0, key.lastIndexOf('@'));
                String id = key.substring(key.lastIndexOf('@') + 1);
                registered.remove(key);
                tokens.values().removeIf(sandbox -> sandbox.name().equals(name) && id.equals(sandbox.id()));
                problems.remove(name);
                if (presentNames.contains(name)) {
                    log.info("Sandbox {} was created again; its previous incarnation's registration is forgotten", name);
                } else {
                    log.info("Sandbox {} is gone; removing its gateway registration", name);
                    gateway.remove(name);
                }
            }
            persist();
        } catch (RuntimeException e) {
            log.warn("Cleaning up the registrations of removed sandboxes failed", e);
        }
    }

    /** What the human has to fix right now, for the dashboard. */
    public List<SandboxProblem> problems() {
        return problems.values().stream()
                .sorted(java.util.Comparator.comparing(SandboxProblem::sandbox))
                .toList();
    }

    static String dynamicModeReason(String sandboxName) {
        return "Sandbox '" + sandboxName + "' is in dynamic MCP mode, and goversbx serves only sandboxes in static MCP mode: "
                + "in dynamic mode an agent can attach any MCP server registered on the host - another sandbox's goversbx "
                + "entry too - and act in its name. sbx fixes the mode when a sandbox is created, so the sandbox has to be "
                + "removed on the host (sbx rm " + sandboxName + ") and created again with `goversbx run`. What lives only "
                + "inside the sandbox is lost; the workspace is not.";
    }

    private static SandboxProblem notServed(String sandboxName, String message, String fix) {
        return new SandboxProblem("not-served", sandboxName, null, message, fix);
    }

    /** Saves a consistent snapshot; serialized so two concurrent registrations can't interleave writes. */
    private synchronized void persist() {
        Map<String, String> tokenToName = new HashMap<>();
        Map<String, String> tokenToId = new HashMap<>();
        tokens.forEach((token, sandbox) -> {
            tokenToName.put(token, sandbox.name());
            if (sandbox.id() != null) {
                tokenToId.put(token, sandbox.id());
            }
        });
        store.save(new RegistrationState(Set.copyOf(registered), tokenToName, tokenToId));
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "gvsbx-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
