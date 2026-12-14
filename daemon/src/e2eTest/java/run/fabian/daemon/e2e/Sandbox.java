package run.fabian.daemon.e2e;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * One throwaway sandbox. Everything the agent side does in the suite goes through here and runs
 * INSIDE the sandbox via {@code sbx exec}: MCP calls go to the sandbox's sbx MCP gateway
 * ({@code $MCP_GATEWAY_URL}), exactly the endpoint a real agent's {@code mcp-gateway} server entry
 * points at. The gateway calls the daemon from the host and adds the identity header there
 * (epic 0006); nothing in here knows a token or the daemon's address.
 */
final class Sandbox {

    /**
     * POSIX sh: one MCP session on the sandbox's gateway, one request (id 2); prints the raw response
     * body. The gateway answers in SSE framing, which {@link ToolResult#parse} reads.
     */
    private static final String MCP_REQUEST = """
            set -e
            [ -n "$MCP_GATEWAY_URL" ] || { echo "NO-GATEWAY"; exit 0; }
            hdr=$(mktemp)
            h1="Content-Type: application/json"; h2="Accept: application/json, text/event-stream"; h3="Authorization: Bearer proxy-managed"
            init='{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"goversbx-e2e","version":"0"}}}'
            curl -sS -D "$hdr" -o /dev/null --max-time 30 -X POST "$MCP_GATEWAY_URL" -H "$h1" -H "$h2" -H "$h3" -d "$init"
            sid=$(grep -i "^mcp-session-id:" "$hdr" | tr -d "\r" | cut -d" " -f2)
            [ -n "$sid" ] || { echo "NO-SESSION"; head -1 "$hdr"; exit 0; }
            curl -sS -o /dev/null --max-time 30 -X POST "$MCP_GATEWAY_URL" -H "$h1" -H "$h2" -H "$h3" -H "mcp-session-id: $sid" \\
              -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
            curl -sS --max-time "$MAX_TIME" -X POST "$MCP_GATEWAY_URL" -H "$h1" -H "$h2" -H "$h3" -H "mcp-session-id: $sid" \\
              -d "{\\"jsonrpc\\":\\"2.0\\",\\"id\\":2,\\"method\\":\\"$METHOD\\",\\"params\\":$PARAMS}"
            """;

    final String name;
    final String agent;
    final Path kit;
    /** Null if created without a workspace bind mount. */
    final Path workspace;
    /** Set when a workspace was asked for but sbx refused the mount and the sandbox was created without one. */
    final String workspaceNote;
    private final E2eConfig config;
    private final Sbx sbx;

    private Sandbox(E2eConfig config, Sbx sbx, String name, String agent, Path kit, Path workspace, String workspaceNote) {
        this.config = config;
        this.sbx = sbx;
        this.name = name;
        this.agent = agent;
        this.kit = kit;
        this.workspace = workspace;
        this.workspaceNote = workspaceNote;
    }

    /**
     * {@code sbx create --static-mcp <anchor> --kit <kit> --name <name> <agent> [<workspace>]}: a
     * sandbox in static MCP mode with the anchor registration attached - what `sbx env create` makes
     * once `goversbx setup` has put the anchor into the user defaults (epic 0006, P3, E8). The anchor
     * must be registered before ({@link E2eEnvironment} does that once the daemon is up).
     * A refused workspace mount (seen on a headless Linux sbx without the admin-settings backend:
     * "mount policy denied") falls back to a workspace-less sandbox and records that.
     */
    static Sandbox create(E2eConfig config, Sbx sbx, String name, String agent, Path kit, Path workspace) {
        if (workspace != null) {
            try {
                Files.createDirectories(workspace);
                Path readme = workspace.resolve("README.md");
                if (!Files.exists(readme)) {
                    Files.writeString(readme, "# goversbx e2e workspace\n\nThrowaway workspace of the goversbx e2e suite.\n");
                }
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        Sbx.Result result = sbx.run(Duration.ofMinutes(15), createArgs(config, name, agent, kit, workspace));
        String note = null;
        if (!result.ok() && workspace != null && result.output().contains("mount policy denied")) {
            note = "sbx refused the workspace bind mount (" + firstLine(result.output(), "mount policy denied")
                    + ") - created without a workspace instead";
            System.out.println("    NOTE: " + note);
            workspace = null;
            result = sbx.run(Duration.ofMinutes(15), createArgs(config, name, agent, kit, workspace));
        }
        if (!result.ok()) {
            fail("sbx create " + name + " failed:\n" + result.output());
        }
        Sandbox sandbox = new Sandbox(config, sbx, name, agent, kit, workspace, note);
        Sbx.Result probe = sandbox.sh("echo e2e-ok");
        if (!probe.ok() || !probe.lastLine().equals("e2e-ok")) {
            fail("sbx exec " + name + " does not work right after create:\n" + probe.output());
        }
        return sandbox;
    }

    /** A sandbox someone else created (the launcher, in LauncherSequenceTest). */
    static Sandbox existing(E2eConfig config, Sbx sbx, String name, String agent, Path kit, Path workspace) {
        return new Sandbox(config, sbx, name, agent, kit, workspace, null);
    }

    /**
     * {@code sbx create} only - no {@code sbx exec} afterwards, so the sandbox has never run a command
     * when this returns (what `goversbx run` sees between create and attach). Returns the sandbox and
     * sbx's create output.
     */
    static Sandbox createWithoutStart(E2eConfig config, Sbx sbx, String name, String agent, Path kit, Path workspace,
                                      StringBuilder createOutput) {
        Sbx.Result result = sbx.run(Duration.ofMinutes(15), createArgs(config, name, agent, kit, workspace));
        if (!result.ok()) {
            fail("sbx create " + name + " failed:\n" + result.output());
        }
        createOutput.append(result.output());
        return new Sandbox(config, sbx, name, agent, kit, workspace, null);
    }

    /**
     * {@code sbx create} without a workspace that, unlike {@link #create}, does not fail when sbx
     * refuses: returns null and appends sbx's output to {@code refusal} (for an agent name sbx may
     * not know, see AntigravityKitTest).
     */
    static Sandbox createIfAccepted(E2eConfig config, Sbx sbx, String name, String agent, Path kit, StringBuilder refusal) {
        Sbx.Result result = sbx.run(Duration.ofMinutes(15), createArgs(config, name, agent, kit, null));
        if (!result.ok()) {
            refusal.append(result.output());
            return null;
        }
        return new Sandbox(config, sbx, name, agent, kit, null, null);
    }

    /**
     * {@code sbx create --name <name> <agent>}: no {@code --static-mcp}, no kit, no workspace - a
     * sandbox in dynamic MCP mode, like a plain `sbx run` elsewhere on the machine. goversbx does not
     * serve it; its agent can attach any registration on the host (epic 0006, E3).
     */
    static Sandbox createDynamic(E2eConfig config, Sbx sbx, String name, String agent) {
        Sbx.Result result = sbx.run(Duration.ofMinutes(15), List.of("create", "--no-progress", "--name", name, agent));
        if (!result.ok()) {
            fail("sbx create " + name + " failed:\n" + result.output());
        }
        return new Sandbox(config, sbx, name, agent, null, null, null);
    }

    private static List<String> createArgs(E2eConfig config, String name, String agent, Path kit, Path workspace) {
        List<String> args = new ArrayList<>(List.of("create", "--no-progress", "--static-mcp", config.anchor,
                "--kit", kit.toString()));
        args.addAll(List.of("--name", name, agent));
        if (workspace != null) {
            args.add(workspace.toString());
        }
        return args;
    }

    private Map<String, String> baseEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        // Only daemonHealth() below reads it - the check that a sandbox cannot call the daemon directly.
        env.put("DAEMON_URL", config.daemonUrlFromSandbox());
        return env;
    }

    /** Runs a POSIX sh snippet inside the sandbox. */
    Sbx.Result sh(String snippet) {
        return sh(Map.of(), Duration.ofMinutes(3), snippet);
    }

    Sbx.Result sh(Map<String, String> extraEnv, Duration timeout, String snippet) {
        Map<String, String> env = baseEnv();
        env.putAll(extraEnv);
        return sbx.exec(name, env, timeout, "sh", "-c", snippet);
    }

    /** `bash -lc` - the agent's login environment (PATH with claude etc.). */
    Sbx.Result bash(Map<String, String> extraEnv, Duration timeout, String snippet) {
        Map<String, String> env = baseEnv();
        env.putAll(extraEnv);
        return sbx.exec(name, env, timeout, "bash", "-lc", snippet);
    }

    /** HTTP status of GET https://host from inside the sandbox ("000" if the connection failed). */
    String httpStatus(String host) {
        Sbx.Result r = sh("curl -sS -o /dev/null -w '%{http_code}' --max-time 20 https://" + host + " 2>/dev/null || true");
        String code = r.lastLine();
        return code.matches("\\d{3}") ? code : "000";
    }

    /** First line of the body the proxy answers with for a blocked host (the 403 explanation). */
    String blockedMessage(String host) {
        return sh("curl -sS --max-time 20 https://" + host + " 2>&1 | head -1 || true").lastLine();
    }

    /** Polls until https://host answers 200 (policy changes take a moment to reach the proxy). */
    boolean becomesReachable(String host, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        String code = httpStatus(host);
        while (!code.equals("200") && System.nanoTime() < deadline) {
            Daemon.sleep(2000);
            code = httpStatus(host);
        }
        return code.equals("200");
    }

    /**
     * Direct call to the daemon from inside the sandbox - the pre-0.8 path. The daemon listens on
     * 127.0.0.1 only now and the kit has no network rule for it: this must fail (ClaudeKitTest).
     */
    String daemonHealth() {
        return sh("curl -sS --max-time 10 \"$DAEMON_URL/api/health\" 2>&1 || true").output().strip();
    }

    boolean fileExists(String path) {
        return sh("test -e '" + path + "' && echo yes || echo no").lastLine().equals("yes");
    }

    String readFile(String path) {
        Sbx.Result r = sh("cat '" + path + "' 2>&1 || true");
        return r.output();
    }

    /** request_network_access(host, reason, timeoutSeconds) through the gateway, blocking up to timeoutSeconds. */
    ToolResult requestAccess(String host, int timeoutSeconds) {
        return callTool("request_network_access",
                "{\"host\":\"" + host + "\",\"reason\":\"goversbx e2e suite\",\"timeoutSeconds\":" + timeoutSeconds + "}",
                Duration.ofSeconds(timeoutSeconds + 60));
    }

    CompletableFuture<ToolResult> requestAccessAsync(String host, int timeoutSeconds) {
        return CompletableFuture.supplyAsync(() -> requestAccess(host, timeoutSeconds));
    }

    ToolResult checkStatus(String requestId) {
        return callTool("check_network_access_status", "{\"requestId\":\"" + requestId + "\"}", Duration.ofSeconds(60));
    }

    /** The anchor's one tool: makes the daemon register the running sandboxes it can serve. */
    ToolResult setup() {
        return callTool("goversbx_setup", "{}", Duration.ofSeconds(120));
    }

    /**
     * The gateway's own `mcp-add` - only a dynamic sandbox has it (E5): attaches a registration of
     * the host to this sandbox by name (E3).
     */
    ToolResult gatewayAdd(String registration) {
        return callTool("mcp-add", "{\"name\":\"" + registration + "\"}", Duration.ofSeconds(90));
    }

    /** One tools/call in a fresh session on this sandbox's gateway. */
    ToolResult callTool(String tool, String argumentsJson, Duration timeout) {
        String body = mcpRequest("tools/call", "{\"name\":\"" + tool + "\",\"arguments\":" + argumentsJson + "}", timeout);
        ToolResult result = !body.contains("data:") && body.contains("curl: (28)")
                ? new ToolResult(ToolResult.NO_ANSWER, true, body)
                : ToolResult.parse(body, 2);
        System.out.println("    tool result: " + result);
        return result;
    }

    /** Names of the tools this sandbox's gateway offers right now (tools/list in a fresh session). */
    List<String> toolNames() {
        String body = mcpRequest("tools/list", "{}", Duration.ofSeconds(90));
        List<String> names = new ArrayList<>();
        ToolResult.response(body, 2).path("result").path("tools").forEach(tool -> names.add(tool.path("name").asText()));
        System.out.println("    tools of " + name + ": " + names);
        return names;
    }

    boolean hasTool(String tool) {
        return toolNames().contains(tool);
    }

    /** Polls tools/list: a registration loaded into a running sandbox shows up within about a second. */
    boolean awaitTool(String tool, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        boolean present = hasTool(tool);
        while (!present && System.nanoTime() < deadline) {
            Daemon.sleep(1000);
            present = hasTool(tool);
        }
        return present;
    }

    /**
     * Makes sure the daemon serves this sandbox: when its gateway lacks the real tools, calls the
     * anchor's goversbx_setup and waits for them. For classes that do not test registration itself.
     */
    void ensureServed() {
        if (hasTool("request_network_access")) {
            return;
        }
        ToolResult setup = setup();
        if (!awaitTool("request_network_access", Duration.ofSeconds(30))) {
            fail(name + " has no request_network_access tool 30s after goversbx_setup answered: " + setup);
        }
    }

    private String mcpRequest(String method, String paramsJson, Duration timeout) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("METHOD", method);
        env.put("PARAMS", paramsJson);
        env.put("MAX_TIME", Long.toString(Math.max(30, timeout.toSeconds() - 30)));
        Sbx.Result r = sh(env, timeout, MCP_REQUEST);
        if (!r.ok()) {
            fail("MCP " + method + " from " + name + " failed (exit " + r.exit() + "):\n" + r.output());
        }
        return r.output();
    }

    /**
     * `sbx rm --force`. The sandbox's gateway registration and its header secret stay behind in sbx
     * (E13): the daemon removes them on its tick (P8), {@link E2eEnvironment#close()} whatever is left.
     */
    void remove() {
        Sbx.Result r = sbx.rmForce(name);
        if (!r.ok()) {
            System.out.println("    WARNING: could not remove sandbox " + name + " - remove it by hand: sbx rm --force " + name);
        }
    }

    private static String firstLine(String text, String containing) {
        for (String line : text.split("\n")) {
            if (line.contains(containing)) {
                return line.strip();
            }
        }
        return text.strip();
    }

    @Override
    public String toString() {
        return name;
    }
}
