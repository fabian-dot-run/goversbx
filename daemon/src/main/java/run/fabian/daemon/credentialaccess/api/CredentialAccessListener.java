package run.fabian.daemon.credentialaccess.api;

/** Lifecycle events for the admin event stream and the dashboard auto-opener. */
public interface CredentialAccessListener {

    void requestCreated(CredentialRequestView request);

    void requestDecided(CredentialRequestView request);

    /** A credential got a new generation, expired or was revoked. */
    void credentialChanged(CredentialView credential);
}
