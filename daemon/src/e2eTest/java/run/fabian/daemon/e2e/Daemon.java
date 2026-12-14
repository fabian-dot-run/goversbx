package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * The real daemon jar, started for real ({@code GOVERSBX_SBX_DRY_RUN=false}) against the real sbx.
 * Its MCP listener is on {@code 127.0.0.1} only (the daemon's default, set here explicitly): the
 * sbx MCP gateway on the host is its only caller, no sandbox reaches it. Reactive registration is
 * limited to this run's sandboxes ({@code GOVERSBX_IDENTITY_SANDBOX_PATTERN}) so the machine's other
 * sandboxes are left alone, and registrations of removed sandboxes are cleaned up on a short tick.
 * The admin API is driven over loopback with a fixed token, like {@code goversbx dashboard} would.
 */
final class Daemon implements AutoCloseable {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** The daemon's tick for removing the registrations of sandboxes that are gone (default 60). */
    static final int CLEANUP_SECONDS = 5;

    final E2eConfig config;
    final Path stateDir;
    final Path log;
    private final Process process;

    private Daemon(E2eConfig config, Path stateDir, Path log, Process process) {
        this.config = config;
        this.stateDir = stateDir;
        this.log = log;
        this.process = process;
    }

    /** Starts (or, with an existing state dir, restarts) the daemon; the log is appended to. */
    static Daemon start(E2eConfig config, Path stateDir, Path log) {
        try {
            Files.createDirectories(stateDir);
            // A copy, taken once per run, as the launcher does: a build that rewrites the jar while
            // the suite runs (seen: NoClassDefFoundError, HTTP 500 from the admin API) must not reach it.
            Path jar = config.runDir.resolve("goversbx-daemon.jar");
            if (!Files.exists(jar)) {
                Files.createDirectories(config.runDir);
                Files.copy(config.daemonJar, jar);
            }
            List<String> command = List.of(javaBinary(), "-jar", jar.toString());
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            Map<String, String> env = builder.environment();
            env.put("GOVERSBX_SBX_DRY_RUN", "false");
            env.put("GOVERSBX_SBX_BINARY", config.sbxBinary.toString());
            env.put("GOVERSBX_IDENTITY_SANDBOX_PATTERN", config.identityPattern());
            env.put("GOVERSBX_SANDBOX_API_PORT", Integer.toString(config.sandboxApiPort));
            env.put("GOVERSBX_SANDBOX_API_BIND", "127.0.0.1");
            env.put("GOVERSBX_IDENTITY_CLEANUP_SECONDS", Integer.toString(CLEANUP_SECONDS));
            env.put("GOVERSBX_ADMIN_PORT", Integer.toString(config.adminPort));
            env.put("GOVERSBX_ADMIN_TOKEN", E2eConfig.ADMIN_TOKEN);
            env.put("GOVERSBX_AUTO_OPEN_DASHBOARD", "false");
            env.put("GOVERSBX_STATE_DIR", stateDir.toString());
            // No XDG_CONFIG_HOME of its own for the daemon (it had one up to 0.7): the daemon's sbx
            // children inherit it, and on a machine without a keychain `sbx secret set` stores the
            // header secret under $XDG_CONFIG_HOME/com.docker.sandboxes - where sandboxd, started with
            // the user's real environment, never looks ("no value is stored for this header
            // placeholder" at `sbx mcp load`, although `secret set` said "Saved"). So the daemon reads
            // the machine's own ~/.config/goversbx (config.properties, gitlab.properties); what matters
            // for the suite is set through the environment above.
            env.remove("XDG_CONFIG_HOME");
            // The daemon itself must talk to loopback/sbx only; a proxied JVM inside a dev sandbox
            // must not send its own admin calls through the sandbox proxy.
            env.remove("JAVA_TOOL_OPTIONS");
            System.out.println("$ " + String.join(" ", command) + "  (state " + stateDir + ", log " + log + ")");
            Daemon daemon = new Daemon(config, stateDir, log, builder.start());
            daemon.awaitHealthy(Duration.ofSeconds(60));
            return daemon;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String javaBinary() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private void awaitHealthy(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                fail("daemon exited during startup (exit " + process.exitValue() + "):\n" + log());
            }
            if (healthy(admin("/api/health")) && healthy(URI.create("http://127.0.0.1:" + config.sandboxApiPort + "/api/health"))) {
                return;
            }
            sleep(200);
        }
        process.destroyForcibly();
        fail("daemon not healthy within " + timeout + ":\n" + log());
    }

    private static boolean healthy(URI uri) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 && response.body().contains("\"ok\"");
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * What the sbx 0.55.0 gateway does first with every registration: {@code initialize}, then the
     * listening stream ({@code GET} with the session id), and nothing else before that GET has
     * answered with response headers (a stream, or 405). A daemon that accepts the GET but sends no
     * bytes makes `sbx create --static-mcp`, `sbx mcp load` and `sbx exec` hang, so this fails the
     * run in seconds instead - from the host, like the gateway, on both endpoints.
     */
    void assertGatewayCanOpenItsListeningStream() {
        for (String endpoint : new String[] {"/mcp/setup", "/mcp"}) {
            URI uri = URI.create(config.daemonUrl() + endpoint);
            HttpResponse<String> initialized = send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                            + "\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"roots\":{\"listChanged\":true},\"elicitation\":{\"form\":{}}},"
                            + "\"clientInfo\":{\"name\":\"docker-sbx\",\"version\":\"0.1.0\"}}}")).build());
            String session = initialized.headers().firstValue("mcp-session-id").orElse(null);
            if (initialized.statusCode() != 200 || session == null) {
                fail("initialize on " + uri + " -> " + initialized.statusCode() + " without a session id: " + initialized.body());
            }
            HttpRequest stream = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                    .header("Accept", "text/event-stream").header("Mcp-Protocol-Version", "2025-11-25")
                    .header("Mcp-Session-Id", session).GET().build();
            try {
                // The headers are all that is asked for: the body of a real stream stays open.
                int status = HTTP.send(stream, HttpResponse.BodyHandlers.ofInputStream()).statusCode();
                System.out.println("    GET " + uri + " (listening stream) answered " + status);
            } catch (java.net.http.HttpTimeoutException e) {
                fail("DAEMON BUG: GET " + uri + " with a valid Mcp-Session-Id sent no response headers within 5s. The sbx 0.55.0 "
                        + "MCP gateway opens this stream right after initialize and waits for the headers, so with this daemon "
                        + "`sbx create --static-mcp`, `sbx mcp load` and `sbx exec` hang. Nothing in the suite can pass.");
            } catch (IOException e) {
                throw new UncheckedIOException("GET " + uri, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    URI admin(String path) {
        return URI.create("http://127.0.0.1:" + config.adminPort + path);
    }

    HttpResponse<String> get(String path) {
        return send(HttpRequest.newBuilder(admin(path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + E2eConfig.ADMIN_TOKEN).build());
    }

    HttpResponse<String> postJson(String path, String body) {
        return send(HttpRequest.newBuilder(admin(path)).timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + E2eConfig.ADMIN_TOKEN)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    JsonNode requests() {
        HttpResponse<String> response = get("/api/requests");
        if (response.statusCode() != 200) {
            fail("GET /api/requests -> " + response.statusCode() + ": " + response.body());
        }
        return parse(response.body());
    }

    List<JsonNode> requestsFor(String host) {
        List<JsonNode> matches = new ArrayList<>();
        requests().forEach(r -> {
            if (host.equals(r.path("host").asText())) {
                matches.add(r);
            }
        });
        return matches;
    }

    Optional<JsonNode> pendingFor(String host) {
        return requestsFor(host).stream().filter(r -> "PENDING".equals(r.path("status").asText())).findFirst();
    }

    JsonNode awaitPending(String host, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<JsonNode> pending = pendingFor(host);
            if (pending.isPresent()) {
                System.out.println("    pending request: " + pending.get());
                return pending.get();
            }
            sleep(500);
        }
        return fail("no pending request for " + host + " within " + timeout + " - most likely the call did not arrive "
                + "through the sandbox's own gateway registration (check `sbx mcp ls`, `sbx inspect <name>`). Requests seen: " + requests()
                + "\nDaemon log tail:\n" + logTail(40));
    }

    /** POST approve/deny; returns the decided request. */
    JsonNode decide(String requestId, String decision) {
        HttpResponse<String> response = postJson("/api/requests/" + requestId + "/" + decision, "{\"decidedBy\":\"e2eTest\"}");
        if (response.statusCode() != 200) {
            fail(decision + " " + requestId + " -> " + response.statusCode() + ": " + response.body());
        }
        JsonNode decided = parse(response.body());
        System.out.println("    " + decision + " -> " + decided);
        return decided;
    }

    JsonNode approve(String requestId) {
        return decide(requestId, "approve");
    }

    JsonNode deny(String requestId) {
        return decide(requestId, "deny");
    }

    /** GET /api/sandboxes/problems: what the human has to fix before a sandbox is served. */
    JsonNode sandboxProblems() {
        HttpResponse<String> response = get("/api/sandboxes/problems");
        if (response.statusCode() != 200) {
            fail("GET /api/sandboxes/problems -> " + response.statusCode() + ": " + response.body());
        }
        return parse(response.body());
    }

    /** POST /api/credential-requests/{id}/approve; {@code expiresAt} null = the daemon's default. */
    JsonNode approveCredential(String requestId, java.time.Instant expiresAt) {
        String body = expiresAt == null ? "{\"decidedBy\":\"e2eTest\"}"
                : "{\"decidedBy\":\"e2eTest\",\"expiresAt\":\"" + expiresAt + "\"}";
        HttpResponse<String> response = postJson("/api/credential-requests/" + requestId + "/approve", body);
        if (response.statusCode() != 200) {
            fail("approve credential request " + requestId + " -> " + response.statusCode() + ": " + response.body()
                    + "\nDaemon log tail:\n" + logTail(40));
        }
        JsonNode decided = parse(response.body());
        System.out.println("    approve credential -> " + decided);
        return decided;
    }

    /** GET /api/credentials: the sandboxes' credentials (never token values). */
    JsonNode credentials() {
        HttpResponse<String> response = get("/api/credentials");
        if (response.statusCode() != 200) {
            fail("GET /api/credentials -> " + response.statusCode() + ": " + response.body());
        }
        return parse(response.body());
    }

    Optional<JsonNode> credentialOf(String sandbox, String provider) {
        for (JsonNode c : credentials()) {
            if (sandbox.equals(c.path("sandbox").asText()) && provider.equals(c.path("provider").asText())) {
                return Optional.of(c);
            }
        }
        return Optional.empty();
    }

    String log() {
        try {
            return Files.readString(log);
        } catch (IOException e) {
            return "<log unreadable: " + e + ">";
        }
    }

    String logTail(int lines) {
        String[] all = log().split("\n");
        int from = Math.max(0, all.length - lines);
        return String.join("\n", List.of(all).subList(from, all.length));
    }

    boolean logContains(String needle) {
        return log().contains(needle);
    }

    /** Command lines of the sbx processes the daemon started and that are still running. */
    List<String> runningSbxCommands() {
        return process.descendants().map(child -> child.info().commandLine().orElse("")).filter(line -> !line.isBlank()).toList();
    }

    /** Kills what the daemon is still waiting for (it runs sbx without a timeout); returns the command lines. */
    List<String> killRunningSbxCommands() {
        List<String> killed = new ArrayList<>();
        process.descendants().forEach(child -> {
            killed.add(child.info().commandLine().orElse("pid " + child.pid()));
            child.destroy();
        });
        return killed;
    }

    /** POST /api/sandboxes/{name}/register - what the launcher does right after `sbx env create`. */
    JsonNode register(String sandbox) {
        HttpResponse<String> response = postJson("/api/sandboxes/" + sandbox + "/register", "");
        if (response.statusCode() != 200) {
            fail("register " + sandbox + " -> " + response.statusCode() + ": " + response.body());
        }
        return parse(response.body());
    }

    boolean isAlive() {
        return process.isAlive();
    }

    /** SIGTERM, like `goversbx stop`. */
    void stop() {
        if (!process.isAlive()) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("daemon did not exit within 15s of SIGTERM");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    @Override
    public void close() {
        stop();
    }

    static JsonNode parse(String json) {
        try {
            return Sbx.JSON.readTree(json);
        } catch (IOException e) {
            throw new AssertionError("not JSON: " + json, e);
        }
    }

    private static HttpResponse<String> send(HttpRequest request) {
        try {
            return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(request.method() + " " + request.uri(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
