package run.fabian.daemon.credentialaccess.domain;

import run.fabian.daemon.credentialaccess.api.CredentialRequestStatus;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Aggregate root for one agent's credential request: pending until a human approves (all or a
 * subset of the requested permissions, with an expiry) or denies it. Mutable like
 * {@code NetworkAccessRequest}: the service holds this instance and decides it in place. A failed
 * approval attempt is recorded and leaves the request pending.
 */
public final class CredentialRequest {

    public static final int MIN_EXPIRES_IN_HOURS = 1;
    public static final int MAX_EXPIRES_IN_HOURS = 168;

    private final UUID id;
    private final String sandbox;
    /** The {@code sbx ls} id of the asking sandbox incarnation; null when unknown. */
    private final String sandboxId;
    private final String provider;
    private final ResourceRef resource;
    private final List<String> requested;
    private final String reason;
    private final int requestedExpiresInHours;
    private final Instant createdAt;

    private CredentialRequestStatus status = CredentialRequestStatus.PENDING;
    private List<String> granted;
    private Instant grantedExpiresAt;
    private Instant decidedAt;
    private String decidedBy;
    private String failure;

    public CredentialRequest(
            UUID id, String sandbox, String sandboxId, String provider, ResourceRef resource, List<String> requested,
            String reason, int requestedExpiresInHours, Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id");
        this.sandbox = Objects.requireNonNull(sandbox, "sandbox");
        this.sandboxId = sandboxId;
        this.provider = Objects.requireNonNull(provider, "provider");
        this.resource = Objects.requireNonNull(resource, "resource");
        this.requested = validPermissions(requested);
        this.reason = reason;
        if (requestedExpiresInHours < MIN_EXPIRES_IN_HOURS || requestedExpiresInHours > MAX_EXPIRES_IN_HOURS) {
            throw new IllegalArgumentException("expiresInHours must be between " + MIN_EXPIRES_IN_HOURS
                    + " and " + MAX_EXPIRES_IN_HOURS + ": " + requestedExpiresInHours);
        }
        this.requestedExpiresInHours = requestedExpiresInHours;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    /**
     * Grants {@code grantedPermissions} (a non-empty subset of the requested ones) until
     * {@code expiresAt}.
     */
    public synchronized void approve(List<String> grantedPermissions, Instant expiresAt, String decidedBy, Instant now) {
        requirePending();
        List<String> grantedNames = validPermissions(grantedPermissions);
        List<String> outside = grantedNames.stream().filter(name -> !requested.contains(name)).toList();
        if (!outside.isEmpty()) {
            throw new IllegalArgumentException("not requested, cannot be granted: " + String.join(", ", outside));
        }
        this.status = CredentialRequestStatus.APPROVED;
        this.granted = grantedNames;
        this.grantedExpiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        this.decidedBy = decidedBy;
        this.decidedAt = Objects.requireNonNull(now, "now");
        this.failure = null;
    }

    public synchronized void deny(String decidedBy, Instant now) {
        requirePending();
        this.status = CredentialRequestStatus.DENIED;
        this.decidedBy = decidedBy;
        this.decidedAt = Objects.requireNonNull(now, "now");
    }

    /** A failed approval attempt; the request stays pending so the human may retry or deny. */
    public synchronized void recordFailure(String message) {
        requirePending();
        this.failure = message;
    }

    public synchronized void requirePending() {
        if (status != CredentialRequestStatus.PENDING) {
            throw new AlreadyDecidedException("Credential request " + id + " was already " + status);
        }
    }

    private static List<String> validPermissions(List<String> permissions) {
        if (permissions == null || permissions.isEmpty()) {
            throw new IllegalArgumentException("at least one permission is required");
        }
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        for (String name : permissions) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("a permission name must not be blank");
            }
            distinct.add(name.strip());
        }
        return List.copyOf(distinct);
    }

    public UUID id() {
        return id;
    }

    public String sandbox() {
        return sandbox;
    }

    public String sandboxId() {
        return sandboxId;
    }

    public String provider() {
        return provider;
    }

    public ResourceRef resource() {
        return resource;
    }

    public List<String> requested() {
        return requested;
    }

    public String reason() {
        return reason;
    }

    public int requestedExpiresInHours() {
        return requestedExpiresInHours;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public synchronized CredentialRequestStatus status() {
        return status;
    }

    /** The granted permissions once approved, else null. */
    public synchronized List<String> granted() {
        return granted;
    }

    public synchronized Instant grantedExpiresAt() {
        return grantedExpiresAt;
    }

    public synchronized Instant decidedAt() {
        return decidedAt;
    }

    public synchronized String decidedBy() {
        return decidedBy;
    }

    /** The last failed approval attempt's message, null if none. */
    public synchronized String failure() {
        return failure;
    }
}
