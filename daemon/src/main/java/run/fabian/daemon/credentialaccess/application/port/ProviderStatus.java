package run.fabian.daemon.credentialaccess.application.port;

/**
 * Whether a provider can mint right now, and where its user token comes from.
 *
 * @param source  {@code glab} (the default, no configuration), {@code command} (set up in the
 *                dashboard) or {@code none}
 * @param user    the provider's user name the token belongs to, when usable
 * @param problem why it is not usable (shown to the agent and in the dashboard), null when usable
 */
public record ProviderStatus(
        boolean usable, String url, String instanceHost, String source, String user, String problem) {
}
