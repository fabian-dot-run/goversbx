package run.fabian.daemon.credentialaccess.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import run.fabian.daemon.credentialaccess.api.CategoryView;
import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.credentialaccess.api.CredentialAccessListener;
import run.fabian.daemon.credentialaccess.api.CredentialRequestOutcome;
import run.fabian.daemon.credentialaccess.api.CredentialRequestRejectedException;
import run.fabian.daemon.credentialaccess.api.CredentialRequestStatus;
import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.credentialaccess.api.CredentialView;
import run.fabian.daemon.credentialaccess.api.CredentialsUnavailableException;
import run.fabian.daemon.credentialaccess.api.PermissionView;
import run.fabian.daemon.credentialaccess.api.ProviderView;
import run.fabian.daemon.credentialaccess.api.ResourceTypeView;
import run.fabian.daemon.credentialaccess.api.ResourceView;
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
import run.fabian.daemon.credentialaccess.domain.CredentialRequest;
import run.fabian.daemon.credentialaccess.domain.CredentialState;
import run.fabian.daemon.credentialaccess.domain.MintedToken;
import run.fabian.daemon.credentialaccess.domain.PendingRevoke;
import run.fabian.daemon.credentialaccess.domain.Permission;
import run.fabian.daemon.credentialaccess.domain.PermissionCatalog;
import run.fabian.daemon.credentialaccess.domain.ResourceKind;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.SandboxCredential;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Application service for the {@code credentialaccess} bounded context. Implements
 * {@link CredentialAccessApi} (the surface the {@code mcp} context uses) and the admin-only use
 * cases (list, approve, deny, provider setup) for the in-context web adapter.
 *
 * <p>Approval is a rotation (epic decision 8), serialized per sandbox: the scope of the sandbox's
 * current credential, read at approval time, plus the granted permissions is minted as a new
 * token, its id saved as a pending revoke, the token attached under the same placeholder, the
 * credential saved (the previous token id now pending), and only then is the previous token
 * revoked. Every token id is in the store before it can be anywhere else, so a restart revokes
 * whatever a crash or a failed revoke left behind. Token values pass through in memory only -
 * never logged, persisted or shown.
 *
 * <p>A credential belongs to one sandbox incarnation (the {@code sbx ls} id): one stored for another
 * id under the same name is from a removed sandbox and is retired (revoked) when the new one asks.
 */
public final class CredentialAccessService implements CredentialAccessApi {

    private static final Logger log = LoggerFactory.getLogger(CredentialAccessService.class);

    static final String DRY_RUN_MESSAGE =
            "credential requests need the daemon in real mode (GOVERSBX_SBX_DRY_RUN=false)";
    static final int DEFAULT_EXPIRES_IN_HOURS = 8;
    static final Duration MIN_EXPIRY = Duration.ofMinutes(1);
    static final Duration MAX_EXPIRY = Duration.ofDays(7);

    private final Map<String, CredentialProvider> providers = new LinkedHashMap<>();
    private final SandboxSecretPort secrets;
    private final CredentialStore store;
    private final HostAccessPort hostAccess;
    private final Clock clock;
    private final boolean dryRun;

    private final Map<UUID, PendingEntry> requests = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> waiters = new ConcurrentHashMap<>();
    /**
     * The latest credential per sandbox and provider, in any state. Guarded by itself, together with
     * {@link #pendingRevokes}, {@link #minting} and {@link #unsaved}.
     */
    private final Map<CredentialKey, SandboxCredential> credentials = new LinkedHashMap<>();
    private final Map<String, ReentrantLock> sandboxLocks = new ConcurrentHashMap<>();
    /** Tokens to revoke, saved with the credentials; retried on every expiry tick. */
    private final Set<PendingRevoke> pendingRevokes = new LinkedHashSet<>();
    /** Pending revokes of approvals still running (minted, not yet saved as a credential): the tick leaves them alone. */
    private final Set<PendingRevoke> minting = new HashSet<>();
    /** The last save failed; the next tick saves again. */
    private boolean unsaved;
    /** sandbox + host pairs already allowed through {@link HostAccessPort} since start. */
    private final Set<String> allowedHosts = ConcurrentHashMap.newKeySet();
    private final List<CredentialAccessListener> listeners = new CopyOnWriteArrayList<>();

    private ScheduledExecutorService scheduler;

    public CredentialAccessService(List<CredentialProvider> providers, SandboxSecretPort secrets,
            CredentialStore store, HostAccessPort hostAccess, Clock clock, boolean dryRun) {
        for (CredentialProvider provider : providers) {
            this.providers.put(provider.name(), provider);
        }
        this.secrets = secrets;
        this.store = store;
        this.hostAccess = hostAccess;
        this.clock = clock;
        this.dryRun = dryRun;
        CredentialStore.Saved saved = store.load();
        for (SandboxCredential credential : saved.credentials()) {
            CredentialKey key = new CredentialKey(credential.sandbox(), credential.provider());
            SandboxCredential known = credentials.get(key);
            if (known == null || credential.generation() >= known.generation()) {
                credentials.put(key, credential);
            }
        }
        pendingRevokes.addAll(saved.pendingRevokes());
        if (!pendingRevokes.isEmpty()) {
            log.info("{} token(s) of the previous run still to revoke - revoking them at the first expiry tick",
                    pendingRevokes.size());
        }
    }

    /** {@code "goversbx-" + provider + "-token-placeholder-v1"}: the same literal for every generation. */
    public static String placeholder(String provider) {
        return "goversbx-" + provider + "-token-placeholder-v1";
    }

    static String envVar(String provider) {
        return provider.toUpperCase(Locale.ROOT) + "_TOKEN";
    }

    // ---- listing ------------------------------------------------------------------------------

    @Override
    public List<ProviderView> providers() {
        return providers.values().stream().map(provider -> {
            ProviderStatus status = provider.status();
            return new ProviderView(provider.name(), status.instanceHost(), placeholder(provider.name()),
                    status.usable(), status.problem(), apiUrlOf(provider));
        }).toList();
    }

    @Override
    public List<CategoryView> categories(String provider) {
        Map<String, List<Permission>> byCategory = catalogOf(knownProvider(provider)).byCategory();
        List<CategoryView> views = new ArrayList<>();
        byCategory.forEach((key, permissions) -> views.add(new CategoryView(key,
                permissions.get(0).categoryName(),
                (int) permissions.stream().map(Permission::resource).distinct().count())));
        return views;
    }

    @Override
    public List<ResourceTypeView> resourceTypes(String provider, String category) {
        CredentialProvider known = knownProvider(provider);
        Map<String, List<Permission>> byResource = byResource(categoryPermissions(known, category));
        List<ResourceTypeView> views = new ArrayList<>();
        byResource.forEach((key, permissions) -> views.add(new ResourceTypeView(key,
                permissions.get(0).resourceName(), permissions.get(0).resourceDescription(), permissions.size())));
        return views;
    }

    @Override
    public List<PermissionView> permissions(String provider, String category, String resourceType) {
        CredentialProvider known = knownProvider(provider);
        Map<String, List<Permission>> byResource = byResource(categoryPermissions(known, category));
        List<Permission> permissions = byResource.get(resourceType);
        if (permissions == null) {
            throw new CredentialRequestRejectedException("unknown resource type '" + resourceType
                    + "' in " + known.name() + " category '" + category + "'; resource types: "
                    + String.join(", ", byResource.keySet()));
        }
        return permissions.stream().map(CredentialAccessService::permissionView).toList();
    }

    @Override
    public List<PermissionView> searchPermissions(String provider, String query, int limit) {
        String needle = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        return catalogOf(knownProvider(provider)).permissions().stream()
                .filter(p -> contains(p.name(), needle) || contains(p.resourceName(), needle)
                        || contains(p.description(), needle))
                .limit(Math.max(0, limit))
                .map(CredentialAccessService::permissionView)
                .toList();
    }

    private static boolean contains(String value, String lowerNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private List<Permission> categoryPermissions(CredentialProvider provider, String category) {
        Map<String, List<Permission>> byCategory = catalogOf(provider).byCategory();
        List<Permission> permissions = category == null ? null : byCategory.get(category);
        if (permissions == null) {
            throw new CredentialRequestRejectedException("unknown category '" + category + "' for "
                    + provider.name() + "; categories: " + String.join(", ", byCategory.keySet()));
        }
        return permissions;
    }

    private static Map<String, List<Permission>> byResource(List<Permission> permissions) {
        return permissions.stream().collect(Collectors.groupingBy(
                Permission::resource, LinkedHashMap::new, Collectors.toList()));
    }

    private static PermissionView permissionView(Permission permission) {
        List<String> grantableOn = new ArrayList<>(2);
        if (permission.grantableOn(ResourceKind.PROJECT)) {
            grantableOn.add("project");
        }
        if (permission.grantableOn(ResourceKind.GROUP)) {
            grantableOn.add("group");
        }
        return new PermissionView(permission.name(), permission.categoryName(), permission.resourceName(),
                permission.description(), List.copyOf(grantableOn));
    }

    // ---- requests -----------------------------------------------------------------------------

    @Override
    public CredentialRequestOutcome request(String sandbox, String sandboxId, String provider, String resourcePath,
            List<String> permissions, String reason, int expiresInHours) {
        if (dryRun) {
            throw new CredentialsUnavailableException(DRY_RUN_MESSAGE);
        }
        if (reason != null && reason.length() > MAX_REASON_LENGTH) {
            throw new CredentialRequestRejectedException("the reason is longer than " + MAX_REASON_LENGTH
                    + " characters - say briefly why the credential is needed");
        }
        CredentialProvider known = knownProvider(provider);
        ProviderStatus status = known.status();
        if (!status.usable()) {
            String problem = status.problem() == null ? "no usable " + known.name() + " token" : status.problem();
            throw new CredentialsUnavailableException(problem + " - set it up once in the goversbx dashboard");
        }
        if (permissions == null || permissions.isEmpty()) {
            throw new CredentialRequestRejectedException("name at least one permission; see list_credential_permissions");
        }
        if (resourcePath == null || resourcePath.isBlank()) {
            throw new CredentialRequestRejectedException("name a " + known.name() + " project or group path as resource");
        }
        PermissionCatalog catalog = catalogOf(known);
        List<Permission> wanted = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String name : permissions) {
            Optional<Permission> permission = name == null ? Optional.empty() : catalog.find(name.strip());
            if (permission.isPresent()) {
                if (!wanted.contains(permission.get())) {
                    wanted.add(permission.get());
                }
            } else {
                unknown.add(String.valueOf(name));
            }
        }
        if (!unknown.isEmpty()) {
            throw new CredentialRequestRejectedException("not in the " + known.name() + " permission catalog: "
                    + String.join(", ", unknown) + " - see list_credential_permissions for valid names");
        }
        ResourceRef resource = describe(known, resourcePath.strip());
        List<String> notGrantable = wanted.stream()
                .filter(p -> !p.grantableOn(resource.kind()))
                .map(Permission::name)
                .toList();
        if (!notGrantable.isEmpty()) {
            throw new CredentialRequestRejectedException("cannot be granted on a " + kindName(resource.kind())
                    + " (" + resource.path() + "): " + String.join(", ", notGrantable)
                    + " - see list_credential_permissions for where each permission applies");
        }
        List<String> names = wanted.stream().map(Permission::name).toList();
        Optional<SandboxCredential> held;
        ReentrantLock lock = lockFor(sandbox);
        lock.lock();
        try {
            held = latestOfIncarnation(sandbox, sandboxId, known.name())
                    .filter(c -> isCurrent(c, clock.instant()) && onInstance(c, status.instanceHost()));
        } finally {
            lock.unlock();
        }
        if (held.isPresent() && held.get().scope().covers(resource, names)) {
            return new CredentialRequestOutcome(credentialView(held.get()), null);
        }
        int hours = Math.max(CredentialRequest.MIN_EXPIRES_IN_HOURS,
                Math.min(CredentialRequest.MAX_EXPIRES_IN_HOURS, expiresInHours));
        CredentialRequest request = new CredentialRequest(UUID.randomUUID(), sandbox, sandboxId, known.name(), resource,
                names, reason, hours, clock.instant());
        List<PermissionView> requested = wanted.stream().map(CredentialAccessService::permissionView).toList();
        waiters.put(request.id(), new CompletableFuture<>());
        requests.put(request.id(), new PendingEntry(request, requested));
        CredentialRequestView view = view(request, requested);
        log.info("Credential request {} from sandbox {}: {} on {} {} for {}h", request.id(), sandbox,
                names, kindName(resource.kind()), resource.path(), hours);
        publish(listener -> listener.requestCreated(view));
        return new CredentialRequestOutcome(null, view);
    }

    private static ResourceRef describe(CredentialProvider provider, String path) {
        try {
            return provider.describe(path);
        } catch (ResourceNotFoundException e) {
            throw new CredentialRequestRejectedException(e.getMessage());
        } catch (ProviderException e) {
            throw new CredentialsUnavailableException(e.getMessage());
        }
    }

    @Override
    public Optional<CredentialRequestView> awaitDecision(UUID requestId, Duration timeout) {
        PendingEntry entry = requests.get(requestId);
        if (entry == null) {
            return Optional.empty();
        }
        CompletableFuture<Void> decided = waiters.get(requestId);
        if (entry.request().status() == CredentialRequestStatus.PENDING && decided != null) {
            try {
                decided.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (TimeoutException | ExecutionException e) {
                // still pending - answer with the current state
            }
        }
        return Optional.of(view(entry));
    }

    @Override
    public Optional<CredentialRequestView> getStatus(UUID requestId) {
        return Optional.ofNullable(requests.get(requestId)).map(this::view);
    }

    public List<CredentialRequestView> list(CredentialRequestStatus statusFilter) {
        return requests.values().stream()
                .filter(entry -> statusFilter == null || entry.request().status() == statusFilter)
                .sorted(Comparator.comparing((PendingEntry entry) -> entry.request().createdAt()).reversed())
                .map(this::view)
                .toList();
    }

    // ---- decisions ----------------------------------------------------------------------------

    /**
     * Approves {@code permissions} (null = all requested) until {@code expiresAt} (null = the
     * default, see {@link #defaultExpiry}: never later than what the sandbox holds now).
     *
     * <p>Only a credential on the provider's current instance counts: one minted on another instance
     * (the setup or glab's host changed) is not merged into the new token and not revoked here - its
     * ids mean nothing on this instance; the new token replaces it in the sandbox, and it stays valid
     * until its date expiry on its own instance (logged as a warning). Only a credential of the
     * requesting sandbox incarnation counts too: one of a removed sandbox with the same name is
     * retired first (see {@link #latestOfIncarnation}).
     *
     * <p>Saves: (1) the new token id as a pending revoke right after the mint - failing that aborts
     * before the token goes anywhere (it is revoked); (2) after the attach, the new credential, with
     * the previous token id pending instead; (3) once the previous token is revoked, without it. A
     * failed save (2) or (3) keeps the state in memory, retried at the next tick - a restart before
     * that revokes the token in the sandbox (fail-safe).
     *
     * @throws NoSuchElementException        unknown request
     * @throws IllegalArgumentException      permissions outside the request, expiresAt out of range
     * @throws run.fabian.daemon.credentialaccess.domain.AlreadyDecidedException already decided
     * @throws ExpiryChoiceRequiredException no expiresAt, and no default that would not extend held rights
     * @throws ApprovalFailedException       mint, the first save or attach failed; the request stays pending
     */
    public CredentialRequestView approve(UUID id, List<String> permissions, Instant expiresAt, String decidedBy) {
        PendingEntry entry = requireRequest(id);
        CredentialRequest request = entry.request();
        request.requirePending();
        if (permissions != null && permissions.stream().anyMatch(name -> name == null || name.isBlank())) {
            throw new IllegalArgumentException("a permission name must not be blank");
        }
        List<String> granted = permissions == null
                ? request.requested()
                : permissions.stream().map(String::strip).distinct().toList();
        List<String> outside = granted.stream().filter(name -> !request.requested().contains(name)).toList();
        if (granted.isEmpty() || !outside.isEmpty()) {
            throw new IllegalArgumentException(granted.isEmpty()
                    ? "grant at least one permission, or deny the request"
                    : "not requested, cannot be granted: " + String.join(", ", outside));
        }
        Instant now = clock.instant();
        if (expiresAt != null && (expiresAt.isBefore(now.plus(MIN_EXPIRY)) || expiresAt.isAfter(now.plus(MAX_EXPIRY)))) {
            throw new IllegalArgumentException("expiresAt must lie between now + 1 minute and now + 7 days: " + expiresAt);
        }
        CredentialProvider provider = providers.get(request.provider());
        CredentialView changed;
        ReentrantLock lock = lockFor(request.sandbox());
        lock.lock();
        try {
            request.requirePending();
            String host = instanceHostOf(provider);
            Optional<SandboxCredential> latest = latestOfIncarnation(request.sandbox(), request.sandboxId(),
                    provider.name());
            Optional<SandboxCredential> active = latest.filter(c -> c.state() == CredentialState.ACTIVE);
            // Revoked after the rotation: the ACTIVE token on this instance, even if just past its expiry
            // (the tick has not caught it yet) - the new record replaces it, nothing else would revoke it.
            Optional<SandboxCredential> replaced = active.filter(c -> onInstance(c, host));
            Optional<SandboxCredential> otherInstance = active.filter(c -> !onInstance(c, host));
            // Merged into the new token: only what the sandbox holds now on this instance.
            Optional<SandboxCredential> previous = replaced.filter(c -> isCurrent(c, now));
            Instant expiry = expiresAt != null ? expiresAt : defaultExpiry(request, previous, now);
            Scope scope = previous.map(SandboxCredential::scope).orElse(Scope.EMPTY)
                    .plus(request.resource(), granted);
            int generation = latest.map(c -> c.generation() + 1).orElse(1);
            String tokenName = "goversbx-" + request.sandbox() + "-" + generation;

            MintedToken token;
            try {
                token = provider.mint(scope, expiry, tokenName);
            } catch (RuntimeException e) {
                throw failed(request, "minting the " + provider.name() + " token failed: " + safeMessage(e), e);
            }
            PendingRevoke fresh = new PendingRevoke(provider.name(), host, token.id());
            // (1) The new id is saved before the token goes anywhere: from here on, a crash revokes it at
            // the next start, and the tick leaves it alone while this approval runs.
            try {
                persist(() -> {
                    pendingRevokes.add(fresh);
                    minting.add(fresh);
                });
            } catch (CredentialStoreException e) {
                discard(fresh);
                throw failed(request, "saving the credentials failed: " + e.getMessage()
                        + "; the new token was revoked", e);
            }
            if (!token.active()) {
                discard(fresh);
                throw failed(request, provider.name() + " created token " + token.id()
                        + " already inactive (expiry " + expiry + "); it was revoked", null);
            }
            try {
                secrets.attach(request.sandbox(), host, envVar(provider.name()), placeholder(provider.name()), token.value());
            } catch (RuntimeException e) {
                discard(fresh);
                throw failed(request, "handing the token to sandbox " + request.sandbox() + " failed: "
                        + safeMessage(e) + "; the new token was revoked", e);
            }
            SandboxCredential next = new SandboxCredential(request.sandbox(), request.sandboxId(), provider.name(), host,
                    scope, expiry, token.id(), generation, CredentialState.ACTIVE);
            Optional<PendingRevoke> retired = replaced.map(old -> new PendingRevoke(provider.name(), old.instanceHost(),
                    old.tokenId()));
            // (2) The sandbox holds the new token now; the previous one is what is left to revoke.
            persistOrRetryLater(() -> {
                credentials.put(keyOf(next), next);
                pendingRevokes.remove(fresh);
                minting.remove(fresh);
                retired.ifPresent(pendingRevokes::add);
            });
            log.info("Credential for sandbox {} on {} rotated to generation {} (token id {}, scope {}, expires {}),"
                            + " approved by {} for request {}",
                    request.sandbox(), host, generation, token.id(), describeScope(scope), expiry, decidedBy, id);
            // (3)
            retired.ifPresent(old -> {
                discard(old);
                log.info("Previous token id {} of sandbox {} retired (generation {})",
                        old.tokenId(), request.sandbox(), generation - 1);
            });
            otherInstance.ifPresent(old -> log.warn("Sandbox {} held token id {} minted on {}, but {} now points at {}:"
                            + " not merged and not revoked; it stays valid until its {} expiry date",
                    old.sandbox(), old.tokenId(), old.instanceHost(), provider.name(), host, provider.name()));
            allowHostOnce(request.sandbox(), host, id);
            request.approve(granted, expiry, decidedBy, now);
            changed = credentialView(next);
        } finally {
            lock.unlock();
        }
        CredentialRequestView view = decided(entry);
        publish(listener -> listener.credentialChanged(changed));
        return view;
    }

    public CredentialRequestView deny(UUID id, String decidedBy) {
        PendingEntry entry = requireRequest(id);
        ReentrantLock lock = lockFor(entry.request().sandbox());
        lock.lock();
        try {
            entry.request().deny(decidedBy, clock.instant());
        } finally {
            lock.unlock();
        }
        log.info("Credential request {} of sandbox {} denied by {}", id, entry.request().sandbox(), decidedBy);
        return decided(entry);
    }

    /**
     * The expiry of an approval without one. It never extends rights the sandbox holds: with a
     * current credential it is that credential's expiry (at most now + 7 days); when that is less
     * than a minute away, there is no such default and a human has to choose. A first grant gets the
     * requested hours from the request's creation (from now, if that is already over).
     */
    private Instant defaultExpiry(CredentialRequest request, Optional<SandboxCredential> current, Instant now) {
        Instant min = now.plus(MIN_EXPIRY);
        Instant max = now.plus(MAX_EXPIRY);
        if (current.isPresent()) {
            Instant held = current.get().expiresAt();
            if (held.isBefore(min)) {
                throw new ExpiryChoiceRequiredException("the sandbox's current " + request.provider()
                        + " credential expires at " + held + ", in less than a minute; any default expiry would"
                        + " extend what it already holds - decide in the dashboard and choose the expiry there");
            }
            return held.isAfter(max) ? max : held;
        }
        Instant expiry = request.createdAt().plus(Duration.ofHours(request.requestedExpiresInHours()));
        if (expiry.isBefore(min)) {
            // decided so late that the requested lifetime is over: give it from now on instead
            expiry = now.plus(Duration.ofHours(request.requestedExpiresInHours()));
        }
        return expiry.isAfter(max) ? max : expiry;
    }

    private ApprovalFailedException failed(CredentialRequest request, String message, RuntimeException cause) {
        request.recordFailure(message);
        if (cause != null) {
            log.warn("Approving credential request {} of sandbox {} failed: {} ({})", request.id(), request.sandbox(),
                    message, cause.getClass().getName());
        } else {
            log.warn("Approving credential request {} of sandbox {} failed: {}", request.id(), request.sandbox(), message);
        }
        return new ApprovalFailedException(message);
    }

    /** Port exceptions carry safe messages by contract; anything else is not shown. */
    private static String safeMessage(RuntimeException e) {
        if (e instanceof ProviderException || e instanceof SecretOperationException) {
            return e.getMessage();
        }
        return "unexpected " + e.getClass().getSimpleName() + " (see the daemon log)";
    }

    private void allowHostOnce(String sandbox, String host, UUID requestId) {
        if (host == null || allowedHosts.contains(sandbox + "\n" + host)) {
            return;
        }
        try {
            hostAccess.allow(sandbox, host, "credential request " + requestId);
            allowedHosts.add(sandbox + "\n" + host);
        } catch (RuntimeException e) {
            log.warn("Allowing {} for sandbox {} failed (credential request {}): {}", host, sandbox, requestId,
                    e.getMessage());
        }
    }

    private CredentialRequestView decided(PendingEntry entry) {
        CompletableFuture<Void> waiter = waiters.get(entry.request().id());
        if (waiter != null) {
            waiter.complete(null);
        }
        CredentialRequestView view = view(entry);
        publish(listener -> listener.requestDecided(view));
        return view;
    }

    // ---- credentials and expiry ---------------------------------------------------------------

    /** The ACTIVE credentials of this sandbox incarnation (what it holds now); a removed namesake's are not. */
    @Override
    public List<CredentialView> credentialsOf(String sandbox, String sandboxId) {
        return snapshot().stream()
                .filter(c -> c.sandbox().equals(sandbox) && c.state() == CredentialState.ACTIVE
                        && !c.ofOtherIncarnationThan(sandboxId))
                .map(this::credentialView)
                .toList();
    }

    /** Every sandbox's latest credential, in any state. */
    public List<CredentialView> credentials() {
        return snapshot().stream()
                .sorted(Comparator.comparing(SandboxCredential::sandbox).thenComparing(SandboxCredential::provider))
                .map(this::credentialView)
                .toList();
    }

    /**
     * One expiry tick: saves again after a failed save, detaches and revokes every ACTIVE credential
     * past its expiry, retries the pending revokes (after a restart: everything the previous run left).
     */
    public void expireDue() {
        saveIfUnsaved();
        Instant now = clock.instant();
        for (SandboxCredential due : snapshot()) {
            if (due.state() != CredentialState.ACTIVE || due.expiresAt().isAfter(now)) {
                continue;
            }
            // A sandbox whose lock is held (an approval, possibly a slow sbx call) is skipped and
            // retried at the next tick, so it cannot hold up the expiry of every other sandbox.
            ReentrantLock lock = lockFor(due.sandbox());
            if (!lock.tryLock()) {
                log.info("Sandbox {} is busy - expiring its {} credential at the next tick", due.sandbox(),
                        due.provider());
                continue;
            }
            CredentialView changed;
            try {
                Optional<SandboxCredential> current = latestCredential(due.sandbox(), due.provider());
                if (current.isEmpty() || current.get().tokenId() != due.tokenId()
                        || current.get().state() != CredentialState.ACTIVE || current.get().expiresAt().isAfter(now)) {
                    continue;
                }
                try {
                    secrets.detach(due.sandbox(), placeholder(due.provider()));
                } catch (RuntimeException e) {
                    log.warn("Detaching the expired {} credential from sandbox {} failed: {}", due.provider(),
                            due.sandbox(), safeMessage(e));
                }
                PendingRevoke token = new PendingRevoke(due.provider(), due.instanceHost(), due.tokenId());
                boolean revoked = tryRevoke(token);
                SandboxCredential expired = due.withState(CredentialState.EXPIRED);
                persistOrRetryLater(() -> {
                    credentials.put(keyOf(expired), expired);
                    if (!revoked) {
                        pendingRevokes.add(token);
                    }
                });
                log.info("Credential of sandbox {} on {} expired: token id {} (generation {}, scope {}) detached",
                        due.sandbox(), due.instanceHost(), due.tokenId(), due.generation(), describeScope(due.scope()));
                changed = credentialView(expired);
            } finally {
                lock.unlock();
            }
            publish(listener -> listener.credentialChanged(changed));
        }
        retryPendingRevokes();
    }

    /** Revokes every pending token except those of approvals still running; drops what is done. */
    private void retryPendingRevokes() {
        List<PendingRevoke> due;
        synchronized (credentials) {
            due = pendingRevokes.stream().filter(revoke -> !minting.contains(revoke)).toList();
        }
        List<PendingRevoke> done = new ArrayList<>();
        for (PendingRevoke revoke : due) {
            if (tryRevoke(revoke)) {
                done.add(revoke);
            }
        }
        if (!done.isEmpty()) {
            persistOrRetryLater(() -> done.forEach(pendingRevokes::remove));
        }
    }

    /**
     * Revokes a pending token now and drops it from the pending ones when that is done; otherwise
     * it stays pending for the expiry tick.
     */
    private void discard(PendingRevoke revoke) {
        boolean done = tryRevoke(revoke);
        persistOrRetryLater(() -> {
            minting.remove(revoke);
            if (done) {
                pendingRevokes.remove(revoke);
            }
        });
    }

    /**
     * Revokes a token on the instance it was minted on. True when nothing is left to do: revoked, or
     * minted on another instance than the provider points at now - nothing is revoked there (that id
     * names some other token): a warning, and the token stays valid until its date expiry on its own
     * instance. False when the revoke has to be retried.
     */
    private boolean tryRevoke(PendingRevoke revoke) {
        CredentialProvider provider = providers.get(revoke.provider());
        if (provider == null) {
            log.warn("Not revoking token id {}: the provider {} is not configured", revoke.tokenId(), revoke.provider());
            return false;
        }
        String current = instanceHostOf(provider);
        if (current != null && !current.equals(revoke.instanceHost())) {
            log.warn("Not revoking token id {}: it was minted on {}, but {} now points at {};"
                            + " it stays valid until its {} expiry date", revoke.tokenId(), revoke.instanceHost(),
                    provider.name(), current, provider.name());
            return true;
        }
        try {
            if (current == null) {
                throw new ProviderException("the " + provider.name() + " instance cannot be resolved");
            }
            provider.revoke(revoke.tokenId());
            log.info("Revoked token id {} on {}", revoke.tokenId(), revoke.instanceHost());
            return true;
        } catch (RuntimeException e) {
            log.warn("Revoking token id {} on {} failed, retrying at the next expiry tick: {}", revoke.tokenId(),
                    revoke.instanceHost(), safeMessage(e));
            return false;
        }
    }

    /** Schedules {@link #expireDue()} once a minute on a daemon thread (first tick right away). */
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "credential-expiry");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleAtFixedRate(this::tick, 0, 1, TimeUnit.MINUTES);
    }

    /**
     * One scheduled tick. Catches everything: an exception escaping a scheduled task cancels every
     * later run, and with it all expiry.
     */
    void tick() {
        try {
            expireDue();
        } catch (Throwable e) {
            log.warn("Credential expiry tick failed: {}", e.getClass().getName());
        }
    }

    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    // ---- providers ----------------------------------------------------------------------------

    /** @throws NoSuchElementException unknown provider */
    public ProviderStatus providerStatus(String provider) {
        return adminProvider(provider).status();
    }

    /** @throws NoSuchElementException unknown provider */
    public ProviderStatus configureProvider(String provider, String url, String tokenCommand) {
        return adminProvider(provider).configure(url, tokenCommand);
    }

    /** Registers a listener for request and credential events; the returned handle removes it again. */
    public Runnable subscribe(CredentialAccessListener listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private CredentialProvider adminProvider(String provider) {
        CredentialProvider known = provider == null ? null : providers.get(provider);
        if (known == null) {
            throw new NoSuchElementException("Provider " + provider + " not found");
        }
        return known;
    }

    private CredentialProvider knownProvider(String provider) {
        CredentialProvider known = provider == null ? null : providers.get(provider);
        if (known == null) {
            throw new CredentialRequestRejectedException("unknown provider '" + provider + "'; providers: "
                    + String.join(", ", providers.keySet()));
        }
        return known;
    }

    private static PermissionCatalog catalogOf(CredentialProvider provider) {
        try {
            return provider.catalog();
        } catch (ProviderException e) {
            throw new CredentialsUnavailableException(e.getMessage());
        }
    }

    // ---- state helpers ------------------------------------------------------------------------

    private ReentrantLock lockFor(String sandbox) {
        return sandboxLocks.computeIfAbsent(sandbox, name -> new ReentrantLock());
    }

    private List<SandboxCredential> snapshot() {
        synchronized (credentials) {
            return List.copyOf(credentials.values());
        }
    }

    private Optional<SandboxCredential> latestCredential(String sandbox, String provider) {
        synchronized (credentials) {
            return Optional.ofNullable(credentials.get(new CredentialKey(sandbox, provider)));
        }
    }

    /**
     * The sandbox's latest credential for a provider, as the incarnation {@code sandboxId} sees it.
     * One minted for another incarnation is from a sandbox removed since (same name, new id; its
     * secret went with it): still ACTIVE, it is retired here - revoked and marked REVOKED - so it is
     * never answered as held and never merged into a new token. An unknown id on either side changes
     * nothing. The caller holds the sandbox's lock.
     */
    private Optional<SandboxCredential> latestOfIncarnation(String sandbox, String sandboxId, String provider) {
        Optional<SandboxCredential> latest = latestCredential(sandbox, provider);
        if (latest.isEmpty() || latest.get().state() != CredentialState.ACTIVE
                || !latest.get().ofOtherIncarnationThan(sandboxId)) {
            return latest;
        }
        SandboxCredential dead = latest.get();
        PendingRevoke token = new PendingRevoke(dead.provider(), dead.instanceHost(), dead.tokenId());
        boolean revoked = tryRevoke(token);
        SandboxCredential retired = dead.withState(CredentialState.REVOKED);
        persistOrRetryLater(() -> {
            credentials.put(keyOf(retired), retired);
            if (!revoked) {
                pendingRevokes.add(token);
            }
        });
        log.info("Sandbox {} was created again (id {}, before {}): the previous one's {} credential (token id {},"
                        + " scope {}) is retired, not carried over", sandbox, sandboxId, dead.sandboxId(), provider,
                dead.tokenId(), describeScope(dead.scope()));
        CredentialView changed = credentialView(retired);
        publish(listener -> listener.credentialChanged(changed));
        return Optional.of(retired);
    }

    /** What the sandbox holds now: ACTIVE and not yet expired (the tick may lag up to a minute). */
    private static boolean isCurrent(SandboxCredential credential, Instant now) {
        return credential.state() == CredentialState.ACTIVE && credential.expiresAt().isAfter(now);
    }

    private static boolean onInstance(SandboxCredential credential, String instanceHost) {
        return instanceHost != null && instanceHost.equals(credential.instanceHost());
    }

    /** The provider's current instance host; null when it cannot be resolved (then nothing matches). */
    private static String instanceHostOf(CredentialProvider provider) {
        try {
            return provider.instanceHost();
        } catch (RuntimeException e) {
            log.warn("Could not resolve the {} instance: {}", provider.name(), safeMessage(e));
            return null;
        }
    }

    private static CredentialKey keyOf(SandboxCredential credential) {
        return new CredentialKey(credential.sandbox(), credential.provider());
    }

    /**
     * Applies {@code change} to the state (under its lock) and saves all of it.
     *
     * @throws CredentialStoreException the save failed; the change stays in memory and the next tick
     *     saves again
     */
    private void persist(Runnable change) {
        synchronized (credentials) {
            change.run();
            try {
                store.save(new CredentialStore.Saved(List.copyOf(credentials.values()), List.copyOf(pendingRevokes)));
                unsaved = false;
            } catch (RuntimeException e) {
                unsaved = true;
                throw e instanceof CredentialStoreException failure ? failure
                        : new CredentialStoreException("saving the credentials failed ("
                                + e.getClass().getSimpleName() + ")", e);
            }
        }
    }

    /** {@link #persist}, logging a failed save: the change is in memory and saved again at the next tick. */
    private void persistOrRetryLater(Runnable change) {
        try {
            persist(change);
        } catch (CredentialStoreException e) {
            log.error("{} - kept in memory and saved again at the next expiry tick; a restart before that"
                    + " revokes the tokens the saved state still lists as pending", e.getMessage());
        }
    }

    private void saveIfUnsaved() {
        synchronized (credentials) {
            if (unsaved) {
                persistOrRetryLater(() -> { });
            }
        }
    }

    private PendingEntry requireRequest(UUID id) {
        PendingEntry entry = requests.get(id);
        if (entry == null) {
            throw new NoSuchElementException("Credential request " + id + " not found");
        }
        return entry;
    }

    private void publish(Consumer<CredentialAccessListener> event) {
        for (CredentialAccessListener listener : listeners) {
            try {
                event.accept(listener);
            } catch (RuntimeException e) {
                log.warn("Credential-access listener failed", e);
            }
        }
    }

    // ---- views --------------------------------------------------------------------------------

    private CredentialRequestView view(PendingEntry entry) {
        return view(entry.request(), entry.requested());
    }

    private CredentialRequestView view(CredentialRequest request, List<PermissionView> requested) {
        CredentialView current = latestCredential(request.sandbox(), request.provider())
                .filter(c -> isCurrent(c, clock.instant()) && !c.ofOtherIncarnationThan(request.sandboxId()))
                .map(this::credentialView).orElse(null);
        return new CredentialRequestView(request.id(), request.sandbox(), request.sandboxId(), request.provider(),
                resourceView(request.resource()), requested, request.reason(), request.requestedExpiresInHours(),
                request.createdAt(), request.status(), request.granted(), request.grantedExpiresAt(),
                request.decidedAt(), request.decidedBy(), current, request.failure());
    }

    private CredentialView credentialView(SandboxCredential credential) {
        List<ScopeEntryView> scope = credential.scope().entries().entrySet().stream()
                .map(e -> new ScopeEntryView(resourceView(e.getKey()), e.getValue().stream().sorted().toList()))
                .toList();
        return new CredentialView(credential.sandbox(), credential.provider(), credential.instanceHost(),
                placeholder(credential.provider()), scope, credential.expiresAt(), credential.tokenId(),
                credential.generation(), credential.state().name().toLowerCase(Locale.ROOT), apiUrlOn(credential));
    }

    /** The REST base of the credential's instance when its provider points there now, else null. */
    private String apiUrlOn(SandboxCredential credential) {
        CredentialProvider provider = providers.get(credential.provider());
        String apiUrl = provider == null ? null : apiUrlOf(provider);
        if (apiUrl == null || credential.instanceHost() == null) {
            return null;
        }
        try {
            return credential.instanceHost().equalsIgnoreCase(URI.create(apiUrl).getHost()) ? apiUrl : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The provider's REST base now; null when it cannot be resolved. */
    private static String apiUrlOf(CredentialProvider provider) {
        try {
            return provider.apiUrl();
        } catch (RuntimeException e) {
            log.warn("Could not resolve the {} API URL: {}", provider.name(), safeMessage(e));
            return null;
        }
    }

    private static ResourceView resourceView(ResourceRef resource) {
        return new ResourceView(resource.path(), kindName(resource.kind()), resource.id(), resource.webUrl());
    }

    private static String kindName(ResourceKind kind) {
        return kind.name().toLowerCase(Locale.ROOT);
    }

    private static String describeScope(Scope scope) {
        return scope.entries().entrySet().stream()
                .map(e -> e.getKey().path() + ": " + String.join(" ", e.getValue().stream().sorted().toList()))
                .collect(Collectors.joining("; ", "[", "]"));
    }

    private record CredentialKey(String sandbox, String provider) {
    }

    private record PendingEntry(CredentialRequest request, List<PermissionView> requested) {
    }
}
