package run.fabian.daemon.credentialaccess.application.port;

/**
 * Driven port: the sandbox-scoped sbx custom secret behind a placeholder. The value travels on
 * stdin and is never logged - also not in dry-run. Failures throw {@link SecretOperationException}.
 */
public interface SandboxSecretPort {

    /** Creates or replaces (same placeholder) the secret for that sandbox and host. */
    void attach(String sandbox, String host, String envVar, String placeholder, String value);

    void detach(String sandbox, String placeholder);
}
