package run.fabian.daemon.credentialaccess.api;

/** Credentials cannot be issued at all right now: dry-run mode, or no usable token source. */
public class CredentialsUnavailableException extends RuntimeException {

    public CredentialsUnavailableException(String message) {
        super(message);
    }
}
