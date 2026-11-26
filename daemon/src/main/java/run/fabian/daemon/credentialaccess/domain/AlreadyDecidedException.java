package run.fabian.daemon.credentialaccess.domain;

/** Thrown when a {@link CredentialRequest} that was already approved or denied is decided again. */
public final class AlreadyDecidedException extends RuntimeException {

    public AlreadyDecidedException(String message) {
        super(message);
    }
}
