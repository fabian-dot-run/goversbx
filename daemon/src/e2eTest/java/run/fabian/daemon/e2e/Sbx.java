package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The real sbx CLI. Every invocation is echoed to stdout (visible in the Gradle report) so a failed
 * run shows exactly what was asked of sbx and what it answered.
 */
final class Sbx {

    /** {@code output} is stdout and stderr interleaved (for messages); {@code stdout} alone is what the daemon parses. */
    record Result(int exit, String output, String stdout) {
        boolean ok() {
            return exit == 0;
        }

        /** Last line, trimmed - `sbx exec` output after the sandbox's own progress noise. */
        String lastLine() {
            String[] lines = output.strip().split("\n");
            return lines[lines.length - 1].strip();
        }
    }

    static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(10);
    /** `sbx mcp ...` and `sbx secret ...` answer within seconds when they answer at all. */
    static final Duration MCP_TIMEOUT = Duration.ofMinutes(2);

    final Path binary;

    Sbx(Path binary) {
        this.binary = binary;
    }

    Result run(String... args) {
        return run(DEFAULT_TIMEOUT, List.of(args));
    }

    Result run(Duration timeout, List<String> args) {
        return run(timeout, args, null);
    }

    /**
     * Runs sbx with {@code stdin} as its standard input (closed right after; null = /dev/null).
     * stdout and stderr go to files, not pipes: a sandboxd that an sbx command starts (`sbx daemon
     * restart`, or any command after the daemon stopped) inherits them and would keep a pipe open
     * long after the command itself has exited. The timeout is enforced: a command still running then
     * is killed and reported as exit 124 with what it printed so far (seen: `sbx create` and
     * `sbx mcp load` waiting forever on an MCP endpoint that does not answer the gateway).
     */
    Result run(Duration timeout, List<String> args, String stdin) {
        List<String> command = new ArrayList<>();
        command.add(binary.toString());
        command.addAll(args);
        System.out.println("$ sbx " + String.join(" ", args) + (stdin == null ? "" : "   [value on stdin]"));
        Path outFile = null;
        Path errFile = null;
        try {
            outFile = Files.createTempFile("goversbx-e2e-sbx-", ".out");
            errFile = Files.createTempFile("goversbx-e2e-sbx-", ".err");
            ProcessBuilder builder = new ProcessBuilder(command)
                    .redirectOutput(outFile.toFile())
                    .redirectError(errFile.toFile());
            if (stdin == null) {
                builder.redirectInput(new File("/dev/null"));
            }
            Process process = builder.start();
            if (stdin != null) {
                try (var in = process.getOutputStream()) {
                    in.write(stdin.getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    // sbx exited (or closed stdin) before reading the value; its exit code tells.
                }
            }
            boolean finished = process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();                       // SIGTERM first: sbx cancels what it started
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            }
            // stderr is kept apart: sbx prints warnings there (e.g. "docker hub refresh lock held by
            // another process") and they must not end up in what we parse as JSON.
            String out = Files.readString(outFile);
            String err = Files.readString(errFile);
            String output = err.isBlank() ? out : out + (out.endsWith("\n") || out.isEmpty() ? "" : "\n") + err;
            if (!finished) {
                System.out.println(indent(output.strip() + "\n<timed out after " + timeout + ", killed>"));
                return new Result(124, output + "\n<timed out after " + timeout + ">", out);
            }
            System.out.println(indent(output.isBlank() ? "<no output> (exit " + process.exitValue() + ")" : output.strip()
                    + (process.exitValue() == 0 ? "" : "\n(exit " + process.exitValue() + ")")));
            return new Result(process.exitValue(), output, out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            deleteQuietly(outFile);
            deleteQuietly(errFile);
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            if (file != null) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ignored) {
            // a temp file left behind
        }
    }

    String version() {
        return run("version").output().strip();
    }

    /** `sbx ls --format json`, or a clear failure (typically "not signed in to Docker"). */
    JsonNode lsJson() {
        Result result = run("ls", "--format", "json");
        if (!result.ok()) {
            throw new IllegalStateException("sbx ls failed: " + result.output().strip());
        }
        try {
            // stdout only, like SbxCliSandboxListAdapter: a warning on stderr is fine, one on stdout is not.
            return JSON.readTree(result.stdout());
        } catch (IOException e) {
            throw new IllegalStateException("sbx ls --format json did not print JSON on stdout (the daemon would fail to parse it): "
                    + result.stdout(), e);
        }
    }

    Optional<JsonNode> sandbox(String name) {
        for (JsonNode row : lsJson()) {
            if (name.equals(row.path("name").asText())) {
                return Optional.of(row);
            }
        }
        return Optional.empty();
    }

    /** `sbx exec -e K=V ... NAME COMMAND...` (stdin closed, like a script would). */
    Result exec(String sandbox, Map<String, String> env, Duration timeout, String... command) {
        List<String> args = new ArrayList<>(List.of("exec"));
        env.forEach((k, v) -> {
            args.add("-e");
            args.add(k + "=" + v);
        });
        args.add(sandbox);
        args.addAll(List.of(command));
        return run(timeout, args);
    }

    Result rmForce(String sandbox) {
        return run("rm", "--force", sandbox);
    }

    Result policyAllowNetwork(String host, String sandbox) {
        return run("policy", "allow", "network", host, "--sandbox", sandbox);
    }

    Result policyLsJson(String sandbox) {
        return run("policy", "ls", sandbox, "--json");
    }

    /** `sbx inspect NAME --format json` as the daemon reads it (stdout only): one object with mcp_mode, mcp_servers, ... */
    JsonNode inspectJson(String sandbox) {
        Result result = run("inspect", sandbox, "--format", "json", "--no-input");
        if (!result.ok()) {
            throw new IllegalStateException("sbx inspect " + sandbox + " failed: " + result.output().strip());
        }
        try {
            return JSON.readTree(result.stdout());
        } catch (IOException e) {
            throw new IllegalStateException("sbx inspect --format json did not print JSON on stdout: " + result.stdout(), e);
        }
    }

    /** `mcp_mode` of a sandbox: "static" or "dynamic". */
    String mcpMode(String sandbox) {
        return inspectJson(sandbox).path("mcp_mode").asText();
    }

    /** `mcp_servers` of a sandbox: the registrations attached to it. */
    List<String> mcpServers(String sandbox) {
        List<String> servers = new ArrayList<>();
        inspectJson(sandbox).path("mcp_servers").forEach(server -> servers.add(server.asText()));
        return servers;
    }

    /** Names in `sbx mcp ls --quiet`; empty when nothing is registered (or sbx prints its "No MCP servers" line). */
    List<String> mcpRegistrations() {
        Result result = run("mcp", "ls", "--quiet", "--no-input");
        if (!result.ok()) {
            throw new IllegalStateException("sbx mcp ls failed: " + result.output().strip());
        }
        return result.stdout().lines().map(String::strip)
                .filter(line -> line.matches("[A-Za-z0-9._-]+")).toList();
    }

    /**
     * `sbx mcp add NAME --url URL` - a registration without a header and without `--skip-ssrf-check`:
     * exactly the definition `sbx env create` makes from a `mcp.servers` entry `{name, url}`. With the
     * flag sbx 0.55.0 takes it for "another definition" and `sbx env create` refuses ("already
     * registered with another definition"). sbx only warns about the loopback address.
     */
    Result mcpAddUrl(String name, String url) {
        return run(MCP_TIMEOUT, List.of("mcp", "add", name, "--url", url, "--no-input"));
    }

    Result mcpLoad(String registration, String sandbox) {
        return run(MCP_TIMEOUT, List.of("mcp", "load", registration, "--sandbox", sandbox, "--no-input"));
    }

    Result mcpUnload(String registration, String sandbox) {
        return run(MCP_TIMEOUT, List.of("mcp", "unload", registration, "--sandbox", sandbox, "--no-input"));
    }

    /**
     * Removes a registration and what `sbx mcp rm` leaves behind (epic 0006, E13): the header secret
     * and its endpoint record. Best effort - a missing one is not an error here.
     */
    void mcpRemoveWithSecrets(String registration) {
        run(MCP_TIMEOUT, List.of("mcp", "rm", "--force", registration, "--no-input"));
        run(MCP_TIMEOUT, List.of("secret", "rm", "mcp:" + registration + ":token", "--force", "--no-input"));
        run(MCP_TIMEOUT, List.of("secret", "rm", "mcp:" + registration + ":token:endpoint", "--force", "--no-input"));
    }

    /** `sbx secret ls` (table); sbx has no JSON form of it. */
    String secretLs() {
        return run("secret", "ls", "--no-input").output();
    }

    Result kitValidate(Path kit) {
        return run("kit", "validate", kit.toString());
    }

    Result help(String... command) {
        List<String> args = new ArrayList<>(List.of(command));
        args.add("--help");
        return run(Duration.ofSeconds(30), args);
    }

    private static String indent(String text) {
        return "    " + text.replace("\n", "\n    ");
    }
}
