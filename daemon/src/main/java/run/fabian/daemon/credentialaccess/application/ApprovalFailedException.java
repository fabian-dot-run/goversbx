package run.fabian.daemon.credentialaccess.application;

/**
 * An approval could not mint or hand over the token; the request stays pending and the sandbox
 * keeps its previous token. The message is safe to show (never a token value).
 */
public final class ApprovalFailedException extends RuntimeException {

    public ApprovalFailedException(String message) {
        super(message);
    }
}
