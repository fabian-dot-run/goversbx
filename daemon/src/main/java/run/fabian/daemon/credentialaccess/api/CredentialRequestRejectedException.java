package run.fabian.daemon.credentialaccess.api;

/**
 * The request is refused before a human sees it (unknown provider/category/permission, resource not
 * found, ...). The message is written for the agent and names valid values where it can.
 */
public class CredentialRequestRejectedException extends RuntimeException {

    public CredentialRequestRejectedException(String message) {
        super(message);
    }
}
