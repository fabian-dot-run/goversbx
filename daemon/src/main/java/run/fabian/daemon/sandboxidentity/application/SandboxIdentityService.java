package run.fabian.daemon.sandboxidentity.application;

import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;
import run.fabian.daemon.sandboxidentity.application.port.SandboxRegistrationStore;
import run.fabian.daemon.sandboxidentity.application.port.SandboxRegistrationStore.RegistrationState;
import run.fabian.daemon.sandboxidentity.application.port.SbxCustomSecretPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort.RunningSandbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Registers the placeholder-substitution secret that lets a sandbox's MCP requests carry a
 * proxy-verified identity (see {@code SbxCustomSecretPort}).
 *
 * <p><strong>The substituted value is a per-sandbox secret token, not the sandbox name.</strong>
 * This is what makes the identity unforgeable: the daemon mints a random token per sandbox, hands
 * it to the sbx proxy as the {@code set-custom --value-stdin}, and keeps a private token &rarr;
 * sandbox map. A sandbox only ever sees the placeholder; the proxy rewrites that placeholder to the
 * sandbox's own token on the way out. A rogue agent that supplies any other header value - a guessed
 * name, another sandbox's name, or the placeholder itself - can never produce a victim's token, so
 * {@link #resolveSandbox(String)} either maps it to the caller's own sandbox or rejects it.
 * (Using the name as the value would not work: the daemon could not tell a proxy-substituted name
 * from one a sandbox typed in by hand, since names are public.)
 *
 * <p>Registration can happen at any time relative to a sandbox's lifecycle - sbx applies custom
 * secrets to already-running sandboxes without a restart - so this is driven reactively by
 * {@link #registerAnyUnregisteredSandboxes()} (called by the {@code mcp} context when it sees a
 * value it can't resolve) as well as proactively via {@link #register(String)} (the admin
 * endpoint).
 *
 * <p><strong>Registrations are durable</strong> ({@link SandboxRegistrationStore}): the secret in
 * sbx outlives the daemon, so the daemon's knowledge of it must too. The registered incarnations
 * and the token map are loaded at construction and saved after every successful registration, so a
 * restarted daemon resolves a registered sandbox's token on its first call - no "please retry", no
 * extra {@code sbx ls}/{@code set-custom}, and no agent giving up after its retries. If the saved
 * state is lost anyway (file deleted, unreadable), the old self-heal still applies: a stale token
 * doesn't resolve, which triggers one re-registration that mints a fresh token and overwrites the
 * sbx secret live, and the next retry works.
 */
public final class SandboxIdentityService implements SandboxIdentityApi {

    private static final Logger log = LoggerFactory.getLogger(SandboxIdentityService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Keeps nothing: for callers (tests, the convenience constructors) that don't need durability. */
    private static final SandboxRegistrationStore NO_STORE = new SandboxRegistrationStore() {
        @Override
        public RegistrationState load() {
            return RegistrationState.empty();
        }

        @Override
        public void save(RegistrationState state) {
        }
    };

    private final SbxCustomSecretPort secretPort;
    private final SbxSandboxListPort listPort;
    private final SandboxRegistrationStore store;
    private final String targetHost;
    private final String envVarName;
    private final String placeholder;
    private final Pattern sandboxNamePattern;
    /**
     * Sandbox incarnations ({@code name + id} from {@code sbx ls}) that carry a secret minted by
     * this daemon (any of its runs - restored from the store). Keyed by id, not just name: removing
     * a sandbox drops its sandbox-scoped secret, and a sandbox created again under the same name
     * must be registered again - keyed by name alone, the daemon would answer "please retry" to it
     * forever (seen on a real host).
     */
    private final Set<String> registered = ConcurrentHashMap.newKeySet();
    /**
     * Minted identity tokens &rarr; the sandbox incarnation each was registered for (name, and the
     * {@code sbx ls} id when known). The proxy substitutes a sandbox's placeholder to its token, so an
     * incoming token resolves back to its sandbox here. Old tokens (after a re-registration) are left
     * in place - each still only ever maps to its own incarnation, so they stay safe; the map grows
     * slowly over a daemon's lifetime, acceptable for now.
     */
    private final Map<String, SandboxRef> tokens = new ConcurrentHashMap<>();

    public SandboxIdentityService(
            SbxCustomSecretPort secretPort, SbxSandboxListPort listPort,
            String targetHost, String envVarName, String placeholder) {
        this(secretPort, listPort, NO_STORE, targetHost, envVarName, placeholder, Pattern.compile(".*"));
    }

    public SandboxIdentityService(
            SbxCustomSecretPort secretPort, SbxSandboxListPort listPort,
            String targetHost, String envVarName, String placeholder, Pattern sandboxNamePattern) {
        this(secretPort, listPort, NO_STORE, targetHost, envVarName, placeholder, sandboxNamePattern);
    }

    /**
     * @param store where registrations survive a daemon restart; its saved state is loaded here
     * @param sandboxNamePattern only running sandboxes whose full name matches are registered by
     *     {@link #registerAnyUnregisteredSandboxes()} - lets a test run (or a shared host) avoid
     *     touching unrelated sandboxes. Explicit {@link #register(String)} calls are not filtered.
     */
    public SandboxIdentityService(
            SbxCustomSecretPort secretPort, SbxSandboxListPort listPort, SandboxRegistrationStore store,
            String targetHost, String envVarName, String placeholder, Pattern sandboxNamePattern) {
        this.secretPort = secretPort;
        this.listPort = listPort;
        this.store = store;
        this.targetHost = targetHost;
        this.envVarName = envVarName;
        this.placeholder = placeholder;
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

    @Override
    public void registerAnyUnregisteredSandboxes() {
        for (RunningSandbox sandbox : listPort.listRunningSandboxes()) {
            String key = sandbox.name() + "@" + sandbox.id();
            if (registered.contains(key) || !sandboxNamePattern.matcher(sandbox.name()).matches()) {
                continue;
            }
            SandboxRegistrationResult result = register(sandbox.name(), sandbox.id(), key);
            if (!result.applied()) {
                log.warn("Failed to register sandbox identity for {}: {}", sandbox.name(), result.output());
            }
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
     * Mints a fresh token for the sandbox, registers it as the substitution secret, and - on
     * success - records (and persists) the token, so {@link #resolveSandbox(String)} recognizes it,
     * and the incarnation key when there is one.
     */
    private SandboxRegistrationResult register(String sandboxName, String sandboxId, String incarnationKey) {
        String token = newToken();
        SbxCustomSecretPort.Result result =
                secretPort.registerPlaceholderSecret(sandboxName, targetHost, envVarName, placeholder, token);
        if (result.applied()) {
            tokens.put(token, new SandboxRef(sandboxName, sandboxId));
            if (incarnationKey != null) {
                registered.add(incarnationKey);
            }
            persist();
        }
        return new SandboxRegistrationResult(sandboxName, result.applied(), result.output());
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
