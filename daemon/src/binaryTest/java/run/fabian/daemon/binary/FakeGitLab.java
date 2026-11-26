package run.fabian.daemon.binary;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static run.fabian.daemon.binary.DaemonProcess.JSON;

/**
 * A stand-in for the few GitLab endpoints the daemon calls (REST + the GraphQL permission catalog),
 * in the test JVM. Records every request (method, path, Authorization, body) and answers from what a
 * test configured. Minted tokens are {@code glpat-fake-<id>}, so a test can look for a value that
 * must never leak.
 */
final class FakeGitLab implements AutoCloseable {

    record Recorded(String method, String path, String authorization, String body) {
    }

    private final HttpServer server;
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final Map<String, JsonNode> projects = new ConcurrentHashMap<>();
    private final Map<String, JsonNode> groups = new ConcurrentHashMap<>();
    private final AtomicLong nextTokenId = new AtomicLong(1000);
    private final AtomicInteger unauthorizedAnswersLeft = new AtomicInteger();
    private volatile String acceptedUserToken = FakeGlab.USER_TOKEN;
    private volatile int mintStatus = 201;
    private volatile boolean mintInactive;
    private volatile boolean failRevokes;
    private final List<Long> revokedIds = new CopyOnWriteArrayList<>();
    private volatile Consumer<Recorded> observer = recorded -> { };

    private FakeGitLab(HttpServer server) {
        this.server = server;
    }

    static FakeGitLab start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeGitLab gitlab = new FakeGitLab(server);
            server.createContext("/", gitlab::handle);
            server.start();
            return gitlab;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The instance URL to hand the daemon as GOVERSBX_GITLAB_URL. */
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    int port() {
        return server.getAddress().getPort();
    }

    FakeGitLab project(String path, long id) {
        projects.put(path, JSON.createObjectNode().put("id", id).put("path_with_namespace", path)
                .put("web_url", url() + "/" + path));
        return this;
    }

    FakeGitLab group(String path, long id) {
        groups.put(path, JSON.createObjectNode().put("id", id).put("full_path", path)
                .put("web_url", url() + "/groups/" + path));
        return this;
    }

    /** The user's token GitLab accepts; anything else gets 401. */
    FakeGitLab acceptUserToken(String token) {
        this.acceptedUserToken = token;
        return this;
    }

    /** The next {@code n} authenticated calls answer 401, whatever the token. */
    FakeGitLab unauthorizedNext(int n) {
        unauthorizedAnswersLeft.set(n);
        return this;
    }

    FakeGitLab mintAnswers(int status) {
        this.mintStatus = status;
        return this;
    }

    /** GitLab's answer for an expires_at in the past: 201, but the token is inactive. */
    FakeGitLab mintInactive(boolean inactive) {
        this.mintInactive = inactive;
        return this;
    }

    /** While set, every {@code DELETE /personal_access_tokens/:id} answers 500 (GitLab unreachable for revokes). */
    FakeGitLab failRevokes(boolean fail) {
        this.failRevokes = fail;
        return this;
    }

    /** Runs in the server thread when a request arrives, before it is answered (e.g. to snapshot other fakes). */
    FakeGitLab onRequest(Consumer<Recorded> observer) {
        this.observer = observer;
        return this;
    }

    List<Recorded> requests() {
        return List.copyOf(requests);
    }

    List<Recorded> requests(String method, String pathPrefix) {
        return requests.stream().filter(r -> r.method().equals(method) && r.path().startsWith(pathPrefix)).toList();
    }

    /** Bodies of every token creation, parsed. */
    List<JsonNode> mints() {
        return requests("POST", "/api/v4/user/personal_access_tokens").stream()
                .map(r -> DaemonProcess.parse(r.body())).toList();
    }

    /** Ids of every token revoked successfully (204), in order; failed attempts are not in here. */
    List<Long> revoked() {
        return List.copyOf(revokedIds);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body;
        try (InputStream in = exchange.getRequestBody()) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getRawPath();
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        Recorded recorded = new Recorded(method, path, authorization, body);
        requests.add(recorded);
        observer.accept(recorded);

        boolean authorized = ("Bearer " + acceptedUserToken).equals(authorization);
        if (!authorized || unauthorizedAnswersLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            answer(exchange, 401, "{\"message\":\"401 Unauthorized\"}");
            return;
        }
        if (method.equals("GET") && path.equals("/api/v4/user")) {
            answer(exchange, 200, "{\"id\":1,\"username\":\"binary-test\"}");
        } else if (method.equals("GET") && path.startsWith("/api/v4/projects/")) {
            JsonNode project = projects.get(decode(path.substring("/api/v4/projects/".length())));
            answer(exchange, project == null ? 404 : 200, project == null ? "{\"message\":\"404 Project Not Found\"}" : project.toString());
        } else if (method.equals("GET") && path.startsWith("/api/v4/groups/")) {
            JsonNode group = groups.get(decode(path.substring("/api/v4/groups/".length())));
            answer(exchange, group == null ? 404 : 200, group == null ? "{\"message\":\"404 Group Not Found\"}" : group.toString());
        } else if (method.equals("POST") && path.equals("/api/graphql")) {
            answer(exchange, 200, catalog());
        } else if (method.equals("POST") && path.equals("/api/v4/user/personal_access_tokens")) {
            mint(exchange, body);
        } else if (method.equals("DELETE") && path.startsWith("/api/v4/personal_access_tokens/")) {
            if (failRevokes) {
                answer(exchange, 500, "{\"message\":\"500 Internal Server Error\"}");
            } else {
                revokedIds.add(Long.parseLong(path.substring("/api/v4/personal_access_tokens/".length())));
                answer(exchange, 204, null);
            }
        } else {
            answer(exchange, 404, "{\"message\":\"404 Not Found\"}");
        }
    }

    private void mint(HttpExchange exchange, String body) throws IOException {
        if (mintStatus != 201) {
            answer(exchange, mintStatus, "{\"message\":\"fake mint failure\"}");
            return;
        }
        JsonNode request = DaemonProcess.parse(body);
        long id = nextTokenId.incrementAndGet();
        ObjectNode token = JSON.createObjectNode()
                .put("id", id)
                .put("name", request.path("name").asText())
                .put("revoked", false)
                .put("active", !mintInactive)
                .put("expires_at", request.path("expires_at").asText())
                .put("token", "glpat-fake-" + id);
        token.set("granular_scopes", request.path("granular_scopes"));
        answer(exchange, 201, token.toString());
    }

    private static String catalog() throws IOException {
        Path fixture = Path.of(System.getProperty("goversbx.fixturesDir")).getParent()
                .resolve("gitlab/access-token-permissions.json");
        return Files.readString(fixture);
    }

    private static String decode(String raw) {
        return URLDecoder.decode(raw, StandardCharsets.UTF_8);
    }

    private static void answer(HttpExchange exchange, int status, String json) throws IOException {
        if (json == null) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
