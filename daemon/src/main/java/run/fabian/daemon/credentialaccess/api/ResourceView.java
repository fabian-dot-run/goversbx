package run.fabian.daemon.credentialaccess.api;

/** A concrete project or group; {@code kind} is {@code project} or {@code group}. */
public record ResourceView(String path, String kind, long id, String webUrl) {
}
