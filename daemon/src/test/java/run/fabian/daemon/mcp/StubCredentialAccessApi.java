package run.fabian.daemon.mcp;

import run.fabian.daemon.credentialaccess.api.CategoryView;
import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.credentialaccess.api.CredentialRequestOutcome;
import run.fabian.daemon.credentialaccess.api.CredentialRequestRejectedException;
import run.fabian.daemon.credentialaccess.api.CredentialRequestStatus;
import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.credentialaccess.api.CredentialView;
import run.fabian.daemon.credentialaccess.api.PermissionView;
import run.fabian.daemon.credentialaccess.api.ProviderView;
import run.fabian.daemon.credentialaccess.api.ResourceTypeView;
import run.fabian.daemon.credentialaccess.api.ResourceView;
import run.fabian.daemon.credentialaccess.api.ScopeEntryView;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hand-written in-memory {@link CredentialAccessApi} for the MCP tests: a tiny gitlab catalog, one
 * visible project {@code acme/shop}, and {@link #approve}/{@link #deny} for the human side.
 */
final class StubCredentialAccessApi implements CredentialAccessApi {

    static final String PLACEHOLDER = "goversbx-gitlab-token-placeholder-v1";
    static final String API_URL = "https://gitlab.com/api/v4";
    static final ResourceView SHOP = new ResourceView("acme/shop", "project", 42, "https://gitlab.com/acme/shop");
    static final List<PermissionView> CATALOG = List.of(
            new PermissionView("read_project", "Projects", "Project", "Read the project", List.of("project", "group")),
            new PermissionView("push_code", "Code", "Code", "Push commits", List.of("project", "group")));

    final AtomicInteger requestCalls = new AtomicInteger();
    final AtomicInteger providerCalls = new AtomicInteger();
    /** Thrown by every call when set: an exception the tools did not expect. */
    volatile RuntimeException unexpected;
    private final Map<UUID, CredentialRequestView> requests = new ConcurrentHashMap<>();
    private final Map<String, CredentialView> credentials = new ConcurrentHashMap<>();

    void hold(String sandbox, List<String> permissions) {
        credentials.put(sandbox, credential(sandbox, permissions));
    }

    synchronized Optional<UUID> pendingId() {
        return requests.values().stream().filter(r -> r.status() == CredentialRequestStatus.PENDING)
                .map(CredentialRequestView::id).findFirst();
    }

    synchronized void approve(UUID id, List<String> granted) {
        CredentialRequestView r = requests.get(id);
        CredentialView c = credential(r.sandbox(), granted);
        credentials.put(r.sandbox(), c);
        requests.put(id, withStatus(r, CredentialRequestStatus.APPROVED, granted, c));
        notifyAll();
    }

    synchronized void deny(UUID id) {
        requests.put(id, withStatus(requests.get(id), CredentialRequestStatus.DENIED, null, null));
        notifyAll();
    }

    @Override
    public List<ProviderView> providers() {
        providerCalls.incrementAndGet();
        throwIfUnexpected();
        return List.of(new ProviderView("gitlab", "gitlab.com", PLACEHOLDER, true, null, API_URL));
    }

    private void throwIfUnexpected() {
        RuntimeException e = unexpected;
        if (e != null) {
            throw e;
        }
    }

    @Override
    public List<CategoryView> categories(String provider) {
        requireGitlab(provider);
        return List.of(new CategoryView("projects", "Projects", 1), new CategoryView("code", "Code", 1));
    }

    @Override
    public List<ResourceTypeView> resourceTypes(String provider, String category) {
        requireGitlab(provider);
        return List.of(new ResourceTypeView("code", "Code", "Repository contents", 1));
    }

    @Override
    public List<PermissionView> permissions(String provider, String category, String resourceType) {
        requireGitlab(provider);
        return List.of(CATALOG.get(1));
    }

    @Override
    public List<PermissionView> searchPermissions(String provider, String query, int limit) {
        requireGitlab(provider);
        return CATALOG.stream().filter(p -> p.name().contains(query)).limit(limit).toList();
    }

    @Override
    public synchronized CredentialRequestOutcome request(String sandbox, String sandboxId, String provider,
            String resourcePath, List<String> permissions, String reason, int expiresInHours) {
        requestCalls.incrementAndGet();
        throwIfUnexpected();
        requireGitlab(provider);
        List<PermissionView> requested = new ArrayList<>();
        for (String name : permissions) {
            requested.add(CATALOG.stream().filter(p -> p.name().equals(name)).findFirst()
                    .orElseThrow(() -> new CredentialRequestRejectedException("unknown permission '" + name + "'")));
        }
        CredentialView held = credentials.get(sandbox);
        if (held != null && held.scope().get(0).permissions().containsAll(permissions)) {
            return new CredentialRequestOutcome(held, null);
        }
        CredentialRequestView view = new CredentialRequestView(UUID.randomUUID(), sandbox, sandboxId, provider, SHOP,
                requested, reason, expiresInHours, Instant.now(), CredentialRequestStatus.PENDING, null, null, null,
                null, held, null);
        requests.put(view.id(), view);
        return new CredentialRequestOutcome(null, view);
    }

    @Override
    public synchronized Optional<CredentialRequestView> awaitDecision(UUID requestId, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (requests.get(requestId).status() == CredentialRequestStatus.PENDING) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                break;
            }
            try {
                wait(Math.max(1, left / 1_000_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return Optional.of(requests.get(requestId));
    }

    @Override
    public Optional<CredentialRequestView> getStatus(UUID requestId) {
        throwIfUnexpected();
        return Optional.ofNullable(requests.get(requestId));
    }

    @Override
    public List<CredentialView> credentialsOf(String sandbox, String sandboxId) {
        throwIfUnexpected();
        CredentialView c = credentials.get(sandbox);
        return c == null ? List.of() : List.of(c);
    }

    private static void requireGitlab(String provider) {
        if (!"gitlab".equals(provider)) {
            throw new CredentialRequestRejectedException("unknown provider '" + provider + "'; valid: gitlab");
        }
    }

    private static CredentialView credential(String sandbox, List<String> permissions) {
        return new CredentialView(sandbox, "gitlab", "gitlab.com", PLACEHOLDER,
                List.of(new ScopeEntryView(SHOP, List.copyOf(permissions))),
                Instant.parse("2026-11-24T23:10:00Z"), 7, 1, "active", API_URL);
    }

    private static CredentialRequestView withStatus(CredentialRequestView r, CredentialRequestStatus status,
            List<String> granted, CredentialView current) {
        return new CredentialRequestView(r.id(), r.sandbox(), r.sandboxId(), r.provider(), r.resource(), r.requested(),
                r.reason(), r.requestedExpiresInHours(), r.createdAt(), status, granted,
                current == null ? null : current.expiresAt(), Instant.now(), "fabian", current, null);
    }
}
