package run.fabian.daemon.credentialaccess.application.port;

/** The provider could not do what was asked; the message is safe to show (no token values). */
public class ProviderException extends RuntimeException {

    public ProviderException(String message) {
        super(message);
    }

    public ProviderException(String message, Throwable cause) {
        super(message, cause);
    }
}
