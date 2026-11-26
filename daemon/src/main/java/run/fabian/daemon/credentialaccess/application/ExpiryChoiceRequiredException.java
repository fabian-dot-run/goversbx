package run.fabian.daemon.credentialaccess.application;

/**
 * An approval without an explicit expiry, when the default would have to extend rights the sandbox
 * already holds (its current credential expires in less than a minute). Nothing was minted; the
 * request stays pending and needs a decision with a chosen expiry, in the dashboard.
 */
public final class ExpiryChoiceRequiredException extends RuntimeException {

    public ExpiryChoiceRequiredException(String message) {
        super(message);
    }
}
