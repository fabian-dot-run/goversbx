package run.fabian.daemon.credentialaccess.api;

/**
 * What {@link CredentialAccessApi#request} did: either the sandbox already held everything asked
 * for ({@code alreadyHeld} set, {@code request} null), or a pending request was created.
 */
public record CredentialRequestOutcome(CredentialView alreadyHeld, CredentialRequestView request) {
}
