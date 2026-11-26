package run.fabian.daemon.credentialaccess.domain;

import java.time.Instant;
import java.util.Objects;

/**
 * The one credential a sandbox holds for one provider instance (epic decision 8): every change is
 * a new token (a new generation) under the same placeholder. Holds the provider's token id for
 * revocation - never the token value.
 *
 * <p>A credential belongs to one sandbox incarnation: {@code sandboxId} is the {@code sbx ls} id of
 * the sandbox it was minted for (null when unknown - saved before ids were recorded, or the request
 * came without one). A sandbox removed and created again under the same name has a new id.
 */
public record SandboxCredential(
        String sandbox,
        String sandboxId,
        String provider,
        String instanceHost,
        Scope scope,
        Instant expiresAt,
        long tokenId,
        int generation,
        CredentialState state) {

    public SandboxCredential {
        Objects.requireNonNull(sandbox, "sandbox");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(state, "state");
    }

    public SandboxCredential withState(CredentialState newState) {
        return new SandboxCredential(sandbox, sandboxId, provider, instanceHost, scope, expiresAt, tokenId, generation,
                newState);
    }

    /**
     * Whether this credential was minted for another incarnation of its sandbox than {@code id}:
     * both ids known and different. An unknown id on either side is no evidence either way.
     */
    public boolean ofOtherIncarnationThan(String id) {
        return sandboxId != null && id != null && !sandboxId.equals(id);
    }
}
