package run.fabian.daemon.credentialaccess.adapter.gitlab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * GitLab's API as far as the provider uses it, on 127.0.0.1 and an ephemeral port: answers are set
 * per {@code "METHOD /raw/path"}, every request is recorded, and only the accepted tokens get past
 * the 401.
 */
final class FakeGitLab implements AutoCloseable {

    record Request(String method, String rawPath, String authorization, String body) {
    }

    private record Answer(int status, String body) {
    }

    private final HttpServer server;
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private volatile Set<String> acceptedTokens;

    private FakeGitLab(HttpServer server, Set<String> acceptedTokens) {
        this.server = server;
        this.acceptedTokens = acceptedTokens;
    }

    static FakeGitLab start(String... acceptedTokens) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            FakeGitLab gitlab = new FakeGitLab(server, Set.of(acceptedTokens));
            server.createContext("/", gitlab::handle);
            server.start();
            return gitlab;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    FakeGitLab accept(String... tokens) {
        acceptedTokens = Set.of(tokens);
        return this;
    }

    /** {@code route} is {@code "METHOD /raw/path"}, e.g. {@code "GET /api/v4/projects/acme%2Fshop"}. */
    FakeGitLab answer(String route, int status, String body) {
        answers.put(route, new Answer(status, body));
        return this;
    }

    List<Request> requests() {
        return List.copyOf(requests);
    }

    List<Request> requests(String route) {
        return requests.stream().filter(r -> (r.method() + " " + r.rawPath()).equals(route)).toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String method = exchange.getRequestMethod();
            String rawPath = exchange.getRequestURI().getRawPath();
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            requests.add(new Request(method, rawPath, authorization, body));

            Answer answer;
            if (authorization == null || acceptedTokens.stream().noneMatch(t -> authorization.equals("Bearer " + t))) {
                answer = new Answer(401, "{\"message\":\"401 Unauthorized\"}");
            } else {
                answer = answers.getOrDefault(method + " " + rawPath, new Answer(404, "{\"message\":\"404 Not Found\"}"));
            }
            byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(answer.status(), answer.status() == 204 ? -1 : bytes.length);
            if (answer.status() != 204) {
                exchange.getResponseBody().write(bytes);
            }
        } finally {
            exchange.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
