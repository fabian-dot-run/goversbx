package run.fabian.daemon.credentialaccess.application.port;

import run.fabian.daemon.credentialaccess.domain.PendingRevoke;
import run.fabian.daemon.credentialaccess.domain.SandboxCredential;

import java.util.List;

/**
 * Driven port: the credentials and the token ids still to revoke survive a daemon restart (token
 * ids, scope, expiry - no values). Every token id is saved here before it can be anywhere else.
 */
public interface CredentialStore {

    /** The last saved state, or an empty one. Never throws: an unreadable entry is skipped on its own. */
    Saved load();

    /** Replaces the saved state; the previous one stays intact when this fails. */
    void save(Saved state) throws CredentialStoreException;

    record Saved(List<SandboxCredential> credentials, List<PendingRevoke> pendingRevokes) {

        public Saved {
            credentials = List.copyOf(credentials);
            pendingRevokes = List.copyOf(pendingRevokes);
        }

        public static Saved empty() {
            return new Saved(List.of(), List.of());
        }
    }
}
