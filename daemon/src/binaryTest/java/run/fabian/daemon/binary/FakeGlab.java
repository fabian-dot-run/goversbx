package run.fabian.daemon.binary;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

/**
 * A scriptable stand-in for the glab CLI, like {@link FakeSbx}: records every invocation (and its
 * working directory) and answers the few commands the daemon uses to find the user's GitLab token
 * (slice-1 M1-M3). The default host only comes from glab's global config ({@code config get host -g});
 * without {@code -g} glab would also read a repo-local config, which the fake refuses as unexpected.
 * {@code api user} plays glab's OAuth refresh: when a refreshed token was set, it replaces the
 * current one.
 */
final class FakeGlab {

    /** The user's token the fake hands out by default (and {@link FakeGitLab} accepts by default). */
    static final String USER_TOKEN = "fake-user-oauth-token";

    private static final String SCRIPT = """
            #!/bin/sh
            d="$(cd "$(dirname "$0")" && pwd)"
            printf '%s\\n' "$*" >> "$d/calls.log"
            pwd -P >> "$d/cwd.log"
            case "$*" in
              "config get host -g") cat "$d/host" ;;
              "config get token --host "*) cat "$d/token" 2>/dev/null ;;
              "config get oauth2_expiry_date --host "*) cat "$d/expiry" 2>/dev/null ;;
              "auth status --hostname "*"--show-token") [ -f "$d/show-token" ] && printf '  \\342\\234\\223 Token found: %s\\n' "$(cat "$d/show-token")" ;;
              "api user --hostname "*) [ -f "$d/refreshed" ] && mv "$d/refreshed" "$d/token"; echo '{}' ;;
              *) echo "fake glab: unexpected: $*" >&2; exit 1 ;;
            esac
            exit 0
            """;

    private final Path dir;

    private FakeGlab(Path dir) {
        this.dir = dir;
    }

    /** glab logged in to {@code host} with {@link #USER_TOKEN} in its config file, expiry unknown. */
    static FakeGlab create(String host) {
        try {
            Path dir = Files.createTempDirectory("fake-glab");
            Path script = dir.resolve("glab");
            Files.writeString(script, SCRIPT);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
            FakeGlab glab = new FakeGlab(dir);
            glab.write("host", host);
            glab.write("token", USER_TOKEN);
            return glab;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Path binary() {
        return dir.resolve("glab");
    }

    /** `config get token` prints nothing (the token lives in the keyring); `--show-token` still has it. */
    FakeGlab tokenOnlyInKeyring() {
        delete("token");
        write("show-token", USER_TOKEN);
        return this;
    }

    /** `config get oauth2_expiry_date` answers this (ISO-8601 with offset). */
    FakeGlab expiry(String iso) {
        write("expiry", iso);
        return this;
    }

    /** The token `glab api user` refreshes to. */
    FakeGlab refreshesTo(String token) {
        write("refreshed", token);
        return this;
    }

    FakeGlab noToken() {
        delete("token");
        return this;
    }

    List<String> calls() {
        try {
            Path log = dir.resolve("calls.log");
            return Files.exists(log) ? Files.readAllLines(log) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The working directory of every invocation so far (physical path). */
    List<String> workingDirectories() {
        try {
            Path log = dir.resolve("cwd.log");
            return Files.exists(log) ? Files.readAllLines(log) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void write(String name, String content) {
        try {
            Files.writeString(dir.resolve(name), content + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void delete(String name) {
        try {
            Files.deleteIfExists(dir.resolve(name));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
