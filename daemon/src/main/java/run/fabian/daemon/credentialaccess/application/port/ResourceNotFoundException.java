package run.fabian.daemon.credentialaccess.application.port;

/** No project or group with that path is visible to the user, or the path cannot name one. */
public class ResourceNotFoundException extends ProviderException {

    private static final int MAX_SHOWN = 200;

    public ResourceNotFoundException(String path) {
        this("no such project or group visible to the user: ", path);
    }

    private ResourceNotFoundException(String prefix, String path) {
        super(prefix + shown(path));
    }

    /** A path that is not a plain {@code group/subgroup/project} path; nothing was looked up. */
    public static ResourceNotFoundException invalidPath(String path) {
        return new ResourceNotFoundException("not a project or group path (segments of letters, digits, '.', '_'"
                + " and '-' separated by single '/', no '.' or '..' segments): ", path);
    }

    private static String shown(String path) {
        String value = String.valueOf(path);
        return value.length() <= MAX_SHOWN ? value : value.substring(0, MAX_SHOWN) + "...";
    }
}
