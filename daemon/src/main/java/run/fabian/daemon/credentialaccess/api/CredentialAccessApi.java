package run.fabian.daemon.credentialaccess.api;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The only thing another bounded context ({@code mcp}) may depend on from {@code credentialaccess}.
 * Admin-only operations (list, approve, deny, setup) stay on the application service, like in
 * {@code networkaccess}. Listing methods throw {@link CredentialRequestRejectedException} for an
 * unknown provider/category/resource type, with a message naming the valid values.
 */
public interface CredentialAccessApi {

    /** Longest {@code reason} a request may carry (it is shown to the human as it is); longer is rejected. */
    int MAX_REASON_LENGTH = 1000;

    List<ProviderView> providers();

    List<CategoryView> categories(String provider);

    List<ResourceTypeView> resourceTypes(String provider, String category);

    List<PermissionView> permissions(String provider, String category, String resourceType);

    /** Permissions whose name, resource or description match; at most {@code limit}. */
    List<PermissionView> searchPermissions(String provider, String query, int limit);

    /**
     * Validates and creates a pending request, or answers at once when the sandbox already holds
     * everything asked for. Throws {@link CredentialRequestRejectedException} (nothing created) or
     * {@link CredentialsUnavailableException} (dry-run, no token source).
     *
     * <p>A credential belongs to one sandbox <em>incarnation</em>: {@code sandboxId} is the
     * {@code sbx ls} id of the asking sandbox (null when unknown). A credential stored for another
     * id under the same name is from a removed sandbox: it is revoked, never answered as held and
     * never merged into a new token.
     */
    CredentialRequestOutcome request(
            String sandbox, String sandboxId, String provider, String resourcePath, List<String> permissions,
            String reason, int expiresInHours);

    Optional<CredentialRequestView> awaitDecision(UUID requestId, Duration timeout);

    Optional<CredentialRequestView> getStatus(UUID requestId);

    /** What this sandbox incarnation holds now ({@code sandboxId} null = unknown, matches any). */
    List<CredentialView> credentialsOf(String sandbox, String sandboxId);
}
