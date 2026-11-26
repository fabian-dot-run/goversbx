package run.fabian.daemon.credentialaccess.domain;

import java.util.Objects;

/**
 * A token that must be revoked and is not yet known to be: a freshly minted token until its
 * credential is saved, the previous generation's token until its revoke went through, or any token
 * whose revoke failed. Persisted, so a restart revokes it too. {@code instanceHost} is where it was
 * minted - its id means nothing on another instance.
 */
public record PendingRevoke(String provider, String instanceHost, long tokenId) {

    public PendingRevoke {
        Objects.requireNonNull(provider, "provider");
    }
}
