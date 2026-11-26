package run.fabian.daemon.credentialaccess.application.port;

/** The credentials could not be saved. The message is safe to show (it never holds a token value). */
public class CredentialStoreException extends RuntimeException {

    public CredentialStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
