package run.fabian.daemon.credentialaccess.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Immutable view of a credential request for the {@code mcp} context and the admin API.
 * {@code sandboxId} is the incarnation that asked ({@code sbx ls} id, null when unknown);
 * {@code current} is the sandbox's credential when the view was made (null if none);
 * {@code granted} and {@code decision*} are set once decided; {@code failure} is the last
 * failed approval attempt (the request then stays pending).
 */
public record CredentialRequestView(
        UUID id,
        String sandbox,
        String sandboxId,
        String provider,
        ResourceView resource,
        List<PermissionView> requested,
        String reason,
        int requestedExpiresInHours,
        Instant createdAt,
        CredentialRequestStatus status,
        List<String> granted,
        Instant grantedExpiresAt,
        Instant decidedAt,
        String decidedBy,
        CredentialView current,
        String failure) {
}
