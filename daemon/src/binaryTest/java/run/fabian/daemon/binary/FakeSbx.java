package run.fabian.daemon.binary;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A scriptable stand-in for the sbx CLI: a POSIX sh script that records every invocation's argv and
 * answers from files in its directory. Lets tests assert the exact commands the daemon runs and
 * inject failures, which the bash stub in scripts/testing/fake-sbx can't.
 */
final class FakeSbx {

    private static final String SCRIPT = """
            #!/bin/sh
            d="$(cd "$(dirname "$0")" && pwd)"
            # `secret set-custom --value-stdin` and `secret set NAME` get their value on stdin; record
            # it next to the argv.
            case " $* " in *" --value-stdin "*|" secret set "*) stdin=" <stdin:$(cat)>" ;; *) stdin="" ;; esac
            printf '%s\\n' "$*$stdin" >> "$d/calls.log"
            case "$1" in ls|secret|policy|inspect|mcp) cmd="$1" ;; *) cmd=other ;; esac
            # `inspect <name>` answers per sandbox when a test said so.
            [ "$cmd" = inspect ] && [ -f "$d/inspect-$2.out" ] && cmd="inspect-$2"
            [ -f "$d/$cmd.out" ] && cat "$d/$cmd.out"
            exit "$(cat "$d/$cmd.exit" 2>/dev/null || echo 0)"
            """;

    private final Path dir;

    private FakeSbx(Path dir) {
        this.dir = dir;
    }

    static FakeSbx create() {
        try {
            Path dir = Files.createTempDirectory("fake-sbx");
            Path script = dir.resolve("sbx");
            Files.writeString(script, SCRIPT);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
            FakeSbx sbx = new FakeSbx(dir);
            sbx.respond("ls", 0, "[]");
            sbx.respond("secret", 0, "secret set");
            sbx.respond("policy", 0, "Added rule (fake sbx)");
            sbx.respond("mcp", 0, "ok (fake sbx)");
            // Every sandbox is static with only the anchor attached, unless a test says otherwise.
            sbx.respond("inspect", 0, inspectJson("static", "goversbx"));
            return sbx;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Path binary() {
        return dir.resolve("sbx");
    }

    /** `sbx ls --format json` answers with these sandboxes, all running. */
    FakeSbx running(String... names) {
        return lsJson(Arrays.stream(names)
                .map(n -> "{\"name\":\"%s\",\"id\":\"id-%s\",\"status\":\"running\",\"agent\":\"claude\"}".formatted(n, n))
                .collect(Collectors.joining(",", "[", "]")));
    }

    FakeSbx lsJson(String json) {
        return respond("ls", 0, json);
    }

    /** `command` is the first sbx argument: ls, secret, policy, inspect or mcp. */
    FakeSbx respond(String command, int exitCode, String output) {
        try {
            Files.writeString(dir.resolve(command + ".out"), output);
            Files.writeString(dir.resolve(command + ".exit"), Integer.toString(exitCode));
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** `sbx inspect <name> --format json` answers with this MCP mode and these attached servers. */
    FakeSbx inspect(String sandboxName, String mode, String... servers) {
        return respond("inspect-" + sandboxName, 0, inspectJson(mode, servers));
    }

    private static String inspectJson(String mode, String... servers) {
        return "{\"mcp_gateway\":true,\"mcp_mode\":\"%s\",\"mcp_servers\":[%s],\"sessions\":0}".formatted(mode,
                Arrays.stream(servers).map(server -> "\"" + server + "\"").collect(Collectors.joining(",")));
    }

    /**
     * The identity token (what {@code secret set} read on stdin) from the most recent
     * {@code secret set mcp:goversbx-<name>:token} call, or null if there was none. Lets a test learn
     * the token the daemon minted for a sandbox - the value the sbx gateway then sends in that
     * sandbox's identity header.
     */
    String tokenFor(String sandboxName) {
        String marker = "secret set mcp:goversbx-" + sandboxName + ":token ";
        String token = null;
        for (String call : calls()) {
            if (call.startsWith(marker)) {
                String value = stdinOf(call);
                if (value != null) {
                    token = value;
                }
            }
        }
        return token;
    }

    /** The value a call (or the daemon's dry-run output) carried on stdin: {@code ... <stdin:VALUE>}. */
    static String stdinOf(String call) {
        int i = call.indexOf("<stdin:");
        int end = call.lastIndexOf('>');
        return i < 0 || end < i ? null : call.substring(i + "<stdin:".length(), end);
    }

    /**
     * Every invocation so far, as its space-joined argv (without the binary itself); a call that
     * read a value from stdin has {@code  <stdin:VALUE>} appended.
     */
    List<String> calls() {
        try {
            Path log = dir.resolve("calls.log");
            return Files.exists(log) ? Files.readAllLines(log) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
