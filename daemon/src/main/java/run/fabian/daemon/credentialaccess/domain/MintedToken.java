package run.fabian.daemon.credentialaccess.domain;

/**
 * A token the provider just created. The value goes straight to the sandbox secret and is never
 * logged, persisted or shown - {@link #toString()} leaves it out on purpose.
 */
public record MintedToken(long id, String value, boolean active) {

    @Override
    public String toString() {
        return "MintedToken[id=" + id + ", active=" + active + "]";
    }
}
