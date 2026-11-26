package run.fabian.daemon.credentialaccess.adapter.gitlab;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import run.fabian.daemon.credentialaccess.application.port.CredentialProvider;
import run.fabian.daemon.credentialaccess.application.port.ProviderException;
import run.fabian.daemon.credentialaccess.application.port.ProviderStatus;
import run.fabian.daemon.credentialaccess.application.port.ResourceNotFoundException;
import run.fabian.daemon.credentialaccess.domain.MintedToken;
import run.fabian.daemon.credentialaccess.domain.Permission;
import run.fabian.daemon.credentialaccess.domain.PermissionCatalog;
import run.fabian.daemon.credentialaccess.domain.ResourceKind;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * {@link CredentialProvider} for one GitLab instance over its REST and GraphQL API
 * ({@code java.net.http}, {@code Authorization: Bearer}), with the user's own token from a
 * {@link CommandTokenSource} - resolved per call and dropped.
 *
 * <p>Which instance and token source: the dashboard's setup ({@link FileGitLabSettings}) when it was
 * saved, else {@code glab} found on {@code PATH} and its default host from glab's global config. The
 * URL is {@code GOVERSBX_GITLAB_URL} when set, else the setup's URL, else {@code https://<glab host>};
 * only {@code GOVERSBX_GITLAB_URL} may be plain http (tests) - the user's token never goes out in
 * cleartext otherwise. Both are looked up again on every call, so a later {@code glab auth login} or a
 * saved setup takes effect at once. Every command (glab, the token command) runs in the daemon's
 * state dir.
 *
 * <p>Before a call a glab token close to its expiry is refreshed through glab; a 401 anyway causes
 * the same refresh (or the command to run again) and one retry; a second 401 is
 * "the GitLab token from &lt;source&gt; is not accepted". Token values never reach a log line or an
 * exception message; GitLab's error messages are passed on, request bodies never.
 *
 * <p>JSON is read and written through Jackson's tree model: no reflection on our own types.
 */
public final class HttpGitLabProvider implements CredentialProvider {

    private static final Logger log = LoggerFactory.getLogger(HttpGitLabProvider.class);

    public static final String NAME = "gitlab";
    static final String DEFAULT_URL = "https://gitlab.com";
    private static final String API_PATH = "/api/v4";
    static final Duration CATALOG_TTL = Duration.ofHours(24);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final String CATALOG_QUERY = "{ accessTokenPermissions { name action resource resourceName"
            + " resourceDescription category categoryName description boundaries } }";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String glabBinary;
    private final FileGitLabSettings settings;
    private final String urlOverride;
    private final Path workingDirectory;
    private final HttpClient http;
    private final Clock clock;

    private PermissionCatalog cachedCatalog;
    private String cachedCatalogUrl;
    private Instant cachedCatalogAt;

    /**
     * @param glabBinary       {@code glab}, looked up on {@code PATH}, or a path to it
     * @param settingsFile     the dashboard's setup, {@code DaemonConfig.gitLabSettingsFile()} in the daemon
     * @param urlOverride      {@code GOVERSBX_GITLAB_URL}, null when unset
     * @param workingDirectory where glab and the token command run: the daemon's state dir
     */
    public HttpGitLabProvider(String glabBinary, Path settingsFile, String urlOverride, Path workingDirectory,
            HttpClient http, Clock clock) {
        this.glabBinary = glabBinary;
        this.settings = new FileGitLabSettings(settingsFile);
        this.urlOverride = urlOverride == null || urlOverride.isBlank() ? null : urlOverride.trim();
        this.workingDirectory = workingDirectory;
        this.http = http;
        this.clock = clock;
    }

    /** Where calls go and with which token source. */
    private record Connection(String url, String instanceHost, CommandTokenSource source) {
    }

    /** A connection, or why there is none (with the URL it would use, for the setup form). */
    private record Resolution(Connection connection, String url, String instanceHost, String problem) {
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public ProviderStatus status() {
        Resolution resolution = resolve();
        if (resolution.connection() == null) {
            return new ProviderStatus(false, resolution.url(), resolution.instanceHost(), "none", null,
                    resolution.problem());
        }
        return check(resolution.connection());
    }

    @Override
    public String instanceHost() {
        return resolve().instanceHost();
    }

    @Override
    public String apiUrl() {
        Resolution resolution = resolve();
        if (resolution.instanceHost() == null) {
            return null;
        }
        String url = resolution.connection() != null ? resolution.connection().url()
                : normalizeUrl(resolution.url(), urlOverride != null);
        return url == null ? null : url + API_PATH;
    }

    @Override
    public ProviderStatus configure(String url, String tokenCommand) {
        // http only next to GOVERSBX_GITLAB_URL (tests); a saved http URL is refused again by resolve().
        String normalized = normalizeUrl(url, urlOverride != null);
        if (normalized == null) {
            return new ProviderStatus(false, url, null, "command", null,
                    "the GitLab URL must be an https URL like " + DEFAULT_URL);
        }
        String host = URI.create(normalized).getHost();
        List<String> argv = CommandTokenSource.split(tokenCommand);
        if (argv.isEmpty()) {
            return new ProviderStatus(false, normalized, host, "command", null, "the token command is empty");
        }
        ProviderStatus checked = check(new Connection(normalized, host,
                CommandTokenSource.ofCommand(argv, workingDirectory)));
        if (!checked.usable()) {
            return checked;
        }
        try {
            settings.save(new FileGitLabSettings.Settings(normalized, String.join(" ", argv)));
        } catch (UncheckedIOException e) {
            log.warn("Could not save the GitLab setup to {}", settings.file(), e);
            return new ProviderStatus(false, normalized, host, "command", checked.user(),
                    "the setup works but could not be saved to " + settings.file());
        }
        log.info("GitLab setup saved to {}: {} as {}", settings.file(), normalized, checked.user());
        return status();
    }

    @Override
    public PermissionCatalog catalog() {
        Connection connection = connection();
        synchronized (this) {
            if (cachedCatalog != null && connection.url().equals(cachedCatalogUrl)
                    && clock.instant().isBefore(cachedCatalogAt.plus(CATALOG_TTL))) {
                return cachedCatalog;
            }
        }
        ObjectNode query = MAPPER.createObjectNode().put("query", CATALOG_QUERY);
        HttpResponse<String> response = send(connection,
                () -> post(URI.create(connection.url() + "/api/graphql"), query));
        if (response.statusCode() != 200) {
            throw failure("reading the permission catalog", response);
        }
        JsonNode root = parse(response.body(), "the permission catalog");
        JsonNode entries = root.path("data").path("accessTokenPermissions");
        if (!entries.isArray()) {
            String error = root.path("errors").path(0).path("message").asText("");
            throw new ProviderException("GitLab answered the permission catalog query without permissions"
                    + (error.isEmpty() ? "" : ": " + truncate(error)));
        }
        List<Permission> permissions = new ArrayList<>();
        for (JsonNode entry : entries) {
            String name = text(entry, "name");
            // Without a category or resource it has no place in the browsable catalog.
            if (name == null || text(entry, "category") == null || text(entry, "resource") == null) {
                continue;
            }
            Set<String> boundaries = new LinkedHashSet<>();
            entry.path("boundaries").forEach(b -> {
                if (b.isTextual()) {
                    boundaries.add(b.asText());
                }
            });
            permissions.add(new Permission(name, text(entry, "action"), text(entry, "resource"),
                    text(entry, "resourceName"), text(entry, "resourceDescription"), text(entry, "category"),
                    text(entry, "categoryName"), text(entry, "description"), boundaries));
        }
        PermissionCatalog catalog = new PermissionCatalog(permissions);
        synchronized (this) {
            cachedCatalog = catalog;
            cachedCatalogUrl = connection.url();
            cachedCatalogAt = clock.instant();
        }
        log.info("Loaded GitLab's permission catalog from {}: {} permissions", connection.url(), permissions.size());
        return catalog;
    }

    /** {@code group/subgroup/project}: segments of {@code [A-Za-z0-9._-]}, none {@code .} or {@code ..}. */
    private static final Pattern RESOURCE_PATH = Pattern.compile("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*");

    static boolean isResourcePath(String path) {
        if (path == null || !RESOURCE_PATH.matcher(path).matches()) {
            return false;
        }
        for (String segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    @Override
    public ResourceRef describe(String path) {
        String trimmed = path == null ? "" : path.trim();
        if (!isResourcePath(trimmed)) {
            throw ResourceNotFoundException.invalidPath(String.valueOf(path));
        }
        Connection connection = connection();
        String encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8);

        HttpResponse<String> project = send(connection, () -> get(api(connection, "/projects/" + encoded)));
        if (project.statusCode() == 200) {
            JsonNode node = resource(project.body(), "the project " + trimmed);
            return new ResourceRef(node.path("path_with_namespace").asText(trimmed), ResourceKind.PROJECT,
                    node.path("id").asLong(), text(node, "web_url"));
        }
        if (project.statusCode() != 404) {
            throw failure("looking up the project " + trimmed, project);
        }
        HttpResponse<String> group = send(connection, () -> get(api(connection, "/groups/" + encoded)));
        if (group.statusCode() == 200) {
            JsonNode node = resource(group.body(), "the group " + trimmed);
            return new ResourceRef(node.path("full_path").asText(trimmed), ResourceKind.GROUP,
                    node.path("id").asLong(), text(node, "web_url"));
        }
        if (group.statusCode() == 404) {
            throw new ResourceNotFoundException(trimmed);
        }
        throw failure("looking up the group " + trimmed, group);
    }

    /** A project or group answer: a JSON object with a positive numeric {@code id}. */
    private static JsonNode resource(String body, String what) {
        JsonNode node = parse(body, what);
        if (!node.isObject() || !node.path("id").canConvertToLong() || node.path("id").asLong() <= 0) {
            throw new ProviderException("GitLab answered the lookup of " + what + " without a project or group id");
        }
        return node;
    }

    @Override
    public MintedToken mint(Scope scope, Instant expiresAt, String tokenName) {
        if (scope.isEmpty()) {
            throw new IllegalArgumentException("cannot mint a token for an empty scope");
        }
        Connection connection = connection();
        // GitLab's expiry is a date and the token dies at midnight UTC of that day (epic fact 8); the
        // daemon revokes at expiresAt itself, the day after is only the backstop.
        LocalDate expiresOn = LocalDate.ofInstant(expiresAt, ZoneOffset.UTC).plusDays(1);
        ObjectNode body = MAPPER.createObjectNode();
        body.put("name", tokenName);
        body.put("description", "Minted by goversbx for a sandbox; revoked by goversbx at " + expiresAt);
        body.put("expires_at", expiresOn.toString());
        ArrayNode scopes = body.putArray("granular_scopes");
        for (Map.Entry<ResourceRef, Set<String>> entry : scope.entries().entrySet()) {
            ObjectNode granular = scopes.addObject();
            granular.put("access", "selected_memberships");
            ArrayNode permissions = granular.putArray("permissions");
            new TreeSet<>(entry.getValue()).forEach(permissions::add);
            ResourceRef resource = entry.getKey();
            granular.putArray(resource.kind() == ResourceKind.PROJECT ? "project_ids" : "group_ids")
                    .add(resource.id());
        }

        HttpResponse<String> response = send(connection,
                () -> post(api(connection, "/user/personal_access_tokens"), body));
        if (response.statusCode() != 201) {
            throw failure("creating the token " + tokenName, response);
        }
        JsonNode node = parse(response.body(), "the created token");
        long id = node.path("id").asLong(-1);
        String value = text(node, "token");
        if (id < 0) {
            throw new ProviderException("GitLab created the token " + tokenName + " but did not return its id");
        }
        if (value == null || value.isEmpty()) {
            // A token nobody can use must not stay valid until its GitLab date.
            try {
                revoke(id);
            } catch (ProviderException e) {
                log.warn("Revoking GitLab token {} ({}), created without a value, failed: {}", id, tokenName,
                        e.getMessage());
                throw new ProviderException("GitLab created the token " + tokenName + " (id " + id
                        + ") but did not return its value; revoking it failed, it expires on " + expiresOn);
            }
            throw new ProviderException("GitLab created the token " + tokenName + " (id " + id
                    + ") but did not return its value; it was revoked");
        }
        boolean active = node.path("active").asBoolean(true);
        log.info("Minted GitLab token {} ({}, {} resources, expires_at {}, active {})",
                id, tokenName, scope.entries().size(), expiresOn, active);
        return new MintedToken(id, value, active);
    }

    @Override
    public void revoke(long tokenId) {
        Connection connection = connection();
        HttpResponse<String> response = send(connection, () -> HttpRequest.newBuilder(
                api(connection, "/personal_access_tokens/" + tokenId)).DELETE());
        int status = response.statusCode();
        if (status == 404) {
            log.info("GitLab token {} was already gone", tokenId);
            return;
        }
        if (status / 100 != 2) {
            throw failure("revoking the token " + tokenId, response);
        }
        log.info("Revoked GitLab token {}", tokenId);
    }

    // --- resolution ---------------------------------------------------------------------------

    private Connection connection() {
        Resolution resolution = resolve();
        if (resolution.connection() == null) {
            throw new ProviderException(resolution.problem());
        }
        return resolution.connection();
    }

    private Resolution resolve() {
        boolean httpAllowed = urlOverride != null;
        Optional<FileGitLabSettings.Settings> saved = settings.load();
        if (saved.isPresent()) {
            String url = urlOverride != null ? urlOverride : saved.get().url();
            List<String> argv = CommandTokenSource.split(saved.get().tokenCommand());
            return connect(url, httpAllowed, CommandTokenSource.ofCommand(argv, workingDirectory));
        }
        String glab = CommandTokenSource.findExecutable(glabBinary);
        if (glab == null) {
            String url = urlOverride != null ? urlOverride : DEFAULT_URL;
            String normalized = normalizeUrl(url, httpAllowed);
            return new Resolution(null, url, normalized == null ? null : URI.create(normalized).getHost(),
                    "glab is not installed (not found on PATH) and no token command is set up");
        }
        String host;
        try {
            host = CommandTokenSource.glabHost(glab, workingDirectory);
        } catch (ProviderException e) {
            String url = urlOverride != null ? urlOverride : DEFAULT_URL;
            return new Resolution(null, url, null, e.getMessage());
        }
        String url = urlOverride != null ? urlOverride : "https://" + host;
        return connect(url, httpAllowed, CommandTokenSource.ofGlab(glab, host, workingDirectory, clock));
    }

    private static Resolution connect(String url, boolean httpAllowed, CommandTokenSource source) {
        String normalized = normalizeUrl(url, httpAllowed);
        if (normalized == null) {
            return new Resolution(null, url, null, "the GitLab URL " + url + " is not an https URL");
        }
        String host = URI.create(normalized).getHost();
        return new Resolution(new Connection(normalized, host, source), normalized, host, null);
    }

    /** {@code GET /user} with the connection's token: the usable check of status and configure. */
    private ProviderStatus check(Connection connection) {
        CommandTokenSource source = connection.source();
        try {
            HttpResponse<String> response = send(connection, () -> get(api(connection, "/user")));
            if (response.statusCode() != 200) {
                return new ProviderStatus(false, connection.url(), connection.instanceHost(), source.source(), null,
                        failure("checking the token (GET /user)", response).getMessage());
            }
            String user = text(parse(response.body(), "the user"), "username");
            return new ProviderStatus(true, connection.url(), connection.instanceHost(), source.source(), user, null);
        } catch (CommandTokenSource.NoTokenException e) {
            // glab without a token is no usable source at all; a configured command stays "command".
            return new ProviderStatus(false, connection.url(), connection.instanceHost(),
                    source.isGlab() ? "none" : source.source(), null, e.getMessage());
        } catch (ProviderException e) {
            return new ProviderStatus(false, connection.url(), connection.instanceHost(), source.source(), null,
                    e.getMessage());
        }
    }

    /**
     * null unless an absolute https URL with a host ({@code http} too when {@code httpAllowed}: only
     * for {@code GOVERSBX_GITLAB_URL}, the tests' fake instance); trailing slashes dropped.
     */
    static String normalizeUrl(String url, boolean httpAllowed) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            boolean schemeOk = "https".equalsIgnoreCase(scheme) || (httpAllowed && "http".equalsIgnoreCase(scheme));
            if (uri.getHost() == null || !schemeOk) {
                return null;
            }
            return trimmed;
        } catch (URISyntaxException e) {
            return null;
        }
    }

    // --- HTTP -----------------------------------------------------------------------------------

    /**
     * One call with a fresh token; on a 401 the source refreshes (glab) or runs again (command) and
     * the call is retried once.
     */
    private HttpResponse<String> send(Connection connection, Supplier<HttpRequest.Builder> request) {
        CommandTokenSource source = connection.source();
        HttpResponse<String> response = exchange(connection, request.get(), source.tokenForCall());
        if (response.statusCode() != 401) {
            return response;
        }
        log.info("GitLab at {} refused the token from {} (401) - refreshing and retrying once",
                connection.url(), source.describe());
        source.refreshAfterRejection();
        response = exchange(connection, request.get(), source.readToken());
        if (response.statusCode() == 401) {
            throw new ProviderException("the GitLab token from " + source.describe() + " is not accepted");
        }
        return response;
    }

    private HttpResponse<String> exchange(Connection connection, HttpRequest.Builder builder, String token) {
        HttpRequest request = authorized(builder, token, connection.url());
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new ProviderException("GitLab at " + connection.url() + " is not reachable ("
                    + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()) + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException("interrupted while calling GitLab at " + connection.url());
        }
    }

    /**
     * The request with the token as bearer. The JDK refuses an invalid header value with an
     * {@link IllegalArgumentException} whose message may quote the value - the token - so that
     * becomes a {@link ProviderException} without it.
     */
    static HttpRequest authorized(HttpRequest.Builder builder, String token, String url) {
        try {
            return builder
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .build();
        } catch (IllegalArgumentException e) {
            throw new ProviderException("the request to GitLab at " + url
                    + " could not be built (the token is not a valid header value)");
        }
    }

    private static URI api(Connection connection, String path) {
        return URI.create(connection.url() + API_PATH + path);
    }

    private static HttpRequest.Builder get(URI uri) {
        return HttpRequest.newBuilder(uri).GET();
    }

    private static HttpRequest.Builder post(URI uri, JsonNode body) {
        String json;
        try {
            json = MAPPER.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
    }

    /** GitLab refused: its status and its own message, never the request. */
    private static ProviderException failure(String action, HttpResponse<String> response) {
        String message = errorMessage(response.body());
        return new ProviderException("GitLab refused " + action + " (HTTP " + response.statusCode() + ")"
                + (message == null ? "" : ": " + message));
    }

    private static String errorMessage(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (JsonProcessingException e) {
            return null;
        }
        for (String field : List.of("message", "error_description", "error")) {
            JsonNode node = root.path(field);
            if (node.isTextual() && !node.asText().isBlank()) {
                return truncate(node.asText());
            }
            if (node.isContainerNode()) {
                return truncate(node.toString());
            }
        }
        return null;
    }

    private static JsonNode parse(String body, String what) {
        try {
            return MAPPER.readTree(body == null ? "" : body);
        } catch (JsonProcessingException e) {
            throw new ProviderException("GitLab answered with unreadable JSON for " + what);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isValueNode() && !value.isNull() ? value.asText() : null;
    }

    private static String truncate(String text) {
        return text.length() <= 300 ? text : text.substring(0, 300) + "...";
    }
}
