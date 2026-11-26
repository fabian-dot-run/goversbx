package run.fabian.daemon.credentialaccess.application.port;

import run.fabian.daemon.credentialaccess.domain.MintedToken;
import run.fabian.daemon.credentialaccess.domain.PermissionCatalog;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.time.Instant;

/**
 * Driven port: one provider instance that mints and revokes scoped, expiring tokens with the
 * user's own credential. Every method may throw {@link ProviderException}.
 */
public interface CredentialProvider {

    /** The provider's name in the tools, e.g. {@code gitlab}. */
    String name();

    ProviderStatus status();

    /**
     * The host of the instance calls go to now (resolved again on every call, without contacting
     * the instance); null when none can be resolved. A credential minted on another instance must
     * not be merged, answered as held or revoked here.
     */
    String instanceHost();

    /**
     * The REST API base of that same instance as a sandbox calls it (GitLab: {@code <url>/api/v4}),
     * resolved like {@link #instanceHost()}; null when none can be resolved.
     */
    String apiUrl();

    /** Re-points the provider at a URL and a token command (the dashboard's one-time setup). */
    ProviderStatus configure(String url, String tokenCommand);

    PermissionCatalog catalog();

    /** The resource behind a path, as the provider sees it; {@link ResourceNotFoundException} if none. */
    ResourceRef describe(String path);

    /** A new token for exactly this scope; the provider's own expiry is a date, see the epic's fact 8. */
    MintedToken mint(Scope scope, Instant expiresAt, String tokenName);

    /** Idempotent: revoking an already revoked token is not an error (slice-1 M5). */
    void revoke(long tokenId);
}
