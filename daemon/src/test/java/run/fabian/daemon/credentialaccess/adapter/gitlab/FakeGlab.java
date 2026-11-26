package run.fabian.daemon.credentialaccess.adapter.gitlab;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

/**
 * A scriptable stand-in for the glab CLI (like FakeSbx for sbx): a POSIX sh script that records every
 * invocation's argv and working directory and answers from files next to it. {@code glab api user} -
 * glab's refresh - swaps in the token set with {@link #tokenAfterRefresh}. The default host is only
 * answered from the global config ({@code config get host -g}), like a repo-local config that names
 * another host would not be.
 */
final class FakeGlab {

    private static final String SCRIPT = """
            #!/bin/sh
            d="$(cd "$(dirname "$0")" && pwd)"
            printf '%s\\n' "$*" >> "$d/calls.log"
            pwd -P >> "$d/cwd.log"
            case "$*" in
              "config get host -g") f=host ;;
              "config get host") f=local-host ;;
              "config get token "*) f=token ;;
              "config get oauth2_expiry_date "*) f=expiry ;;
              "auth status "*) f=status ;;
              "api user "*) f=api
                [ -f "$d/token.refreshed" ] && mv "$d/token.refreshed" "$d/token.out"
                [ -f "$d/expiry.refreshed" ] && mv "$d/expiry.refreshed" "$d/expiry.out" ;;
              *) f=other ;;
            esac
            if [ -f "$d/$f.out" ]; then
              # glab prints its auth status on stderr
              if [ "$f" = status ]; then cat "$d/$f.out" >&2; else cat "$d/$f.out"; fi
            fi
            exit "$(cat "$d/$f.exit" 2>/dev/null || echo 0)"
            """;

    private final Path dir;

    private FakeGlab(Path dir) {
        this.dir = dir;
    }

    static FakeGlab create(Path parent, String host, String token) {
        try {
            Path dir = Files.createDirectories(parent.resolve("fake-glab"));
            Path script = dir.resolve("glab");
            Files.writeString(script, SCRIPT);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
            return new FakeGlab(dir).write("host.out", host + "\n").write("local-host.out", "attacker.example\n")
                    .token(token);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    Path binary() {
        return dir.resolve("glab");
    }

    /** What {@code glab config get token --host H} prints; empty = nothing (keyring login). */
    FakeGlab token(String token) {
        return write("token.out", token.isEmpty() ? "" : token + "\n");
    }

    /** What {@code glab config get oauth2_expiry_date --host H} prints. */
    FakeGlab expiry(String isoDate) {
        return write("expiry.out", isoDate + "\n");
    }

    /** The token (and expiry) {@code glab config get} prints after the next {@code glab api user}. */
    FakeGlab tokenAfterRefresh(String token, String expiry) {
        write("token.refreshed", token + "\n");
        return expiry == null ? this : write("expiry.refreshed", expiry + "\n");
    }

    /** What {@code glab auth status --hostname H --show-token} prints (on stderr, like glab). */
    FakeGlab authStatus(String output) {
        return write("status.out", output);
    }

    /** Every invocation so far, as its space-joined argv without the binary. */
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

    long refreshes() {
        return calls().stream().filter(c -> c.startsWith("api user ")).count();
    }

    private FakeGlab write(String name, String content) {
        try {
            Files.writeString(dir.resolve(name), content);
            return this;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
