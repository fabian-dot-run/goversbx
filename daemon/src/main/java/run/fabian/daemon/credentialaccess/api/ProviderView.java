package run.fabian.daemon.credentialaccess.api;

/**
 * A provider as the tools list it, with the placeholder a sandbox uses for its token and the
 * instance's REST base ({@code apiUrl}, e.g. {@code https://gitlab.com/api/v4}; null when no
 * instance can be resolved).
 */
public record ProviderView(String name, String instanceHost, String placeholder, boolean usable, String problem,
        String apiUrl) {
}
