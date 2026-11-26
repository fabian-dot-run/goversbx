package run.fabian.daemon.credentialaccess.api;

import java.time.Instant;
import java.util.List;

/**
 * What a sandbox holds for one provider - never the token value. {@code apiUrl} is the instance's
 * REST base (e.g. {@code https://gitlab.com/api/v4}) when the credential is on the instance the
 * provider points at now, else null.
 */
public record CredentialView(
        String sandbox,
        String provider,
        String instanceHost,
        String placeholder,
        List<ScopeEntryView> scope,
        Instant expiresAt,
        long tokenId,
        int generation,
        String state,
        String apiUrl) {
}
