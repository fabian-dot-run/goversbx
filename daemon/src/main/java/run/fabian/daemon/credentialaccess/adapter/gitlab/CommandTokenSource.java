package run.fabian.daemon.credentialaccess.adapter.gitlab;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import run.fabian.daemon.credentialaccess.application.port.ProviderException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Where the user's own GitLab token comes from: the stdout of a command, run as an argv list (never
 * through a shell) in the daemon's state dir each time a token is needed, and dropped after the call.
 *
 * <ul>
 *   <li>{@code glab} (the default, no configuration): {@code glab config get token --host H}, falling
 *       back to the token line of {@code glab auth status --hostname H --show-token} when that prints
 *       nothing (token in the OS keyring). glab's OAuth token expires; before a call, when
 *       {@code glab config get oauth2_expiry_date --host H} is past or less than five minutes away,
 *       {@code glab api user --hostname H} makes glab refresh it, then the token is read again.</li>
 *   <li>{@code command} (set up in the dashboard): any command line, split on whitespace into argv -
 *       no quoting, pipes or variables.</li>
 * </ul>
 *
 * <p>A token is exactly one line of visible, non-space ASCII; any other output is "no token", with
 * a message that never contains the output. Neither the token nor any command output is ever
 * logged; only exit codes are.
 */
public final class CommandTokenSource {

    private static final Logger log = LoggerFactory.getLogger(CommandTokenSource.class);

    static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);
    static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    static final String DEFAULT_HOST = "gitlab.com";

    /** No token could be obtained at all (as opposed to a token GitLab then refused). */
    static final class NoTokenException extends ProviderException {
        NoTokenException(String message) {
            super(message);
        }
    }

    private final String source;
    private final List<String> command;
    private final String glab;
    private final String host;
    private final Path workingDirectory;
    private final Clock clock;

    private CommandTokenSource(String source, List<String> command, String glab, String host, Path workingDirectory,
            Clock clock) {
        this.source = source;
        this.command = command;
        this.glab = glab;
        this.host = host;
        this.workingDirectory = workingDirectory;
        this.clock = clock;
    }

    /** A dashboard-configured command, already split into argv, run in {@code workingDirectory}. */
    public static CommandTokenSource ofCommand(List<String> argv, Path workingDirectory) {
        if (argv.isEmpty()) {
            throw new IllegalArgumentException("empty token command");
        }
        return new CommandTokenSource("command", List.copyOf(argv), null, null, workingDirectory, null);
    }

    /** glab's token for {@code host}; {@code glabExecutable} as found by {@link #findExecutable}. */
    public static CommandTokenSource ofGlab(String glabExecutable, String host, Path workingDirectory, Clock clock) {
        return new CommandTokenSource("glab", null, glabExecutable, host, workingDirectory, clock);
    }

    /** The settings' {@code tokenCommand} as argv: split on whitespace, no shell semantics. */
    public static List<String> split(String tokenCommand) {
        if (tokenCommand == null || tokenCommand.isBlank()) {
            return List.of();
        }
        return Arrays.asList(tokenCommand.trim().split("\\s+"));
    }

    /**
     * The executable to run for {@code binary}: a path is taken as it is, a bare name is looked up on
     * {@code PATH}. Null when there is none.
     */
    public static String findExecutable(String binary) {
        if (binary == null || binary.isBlank()) {
            return null;
        }
        if (binary.contains(File.separator)) {
            return Files.isExecutable(Path.of(binary)) ? binary : null;
        }
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isEmpty()) {
                continue;
            }
            Path candidate = Path.of(dir, binary);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return null;
    }

    /**
     * glab's default instance from its <b>global</b> config ({@code glab config get host -g}),
     * {@code gitlab.com} when it prints none. Never a repo-local config: that one is writable by
     * whoever controls the working tree.
     */
    public static String glabHost(String glabExecutable, Path workingDirectory) {
        Output out = runOrFail(List.of(glabExecutable, "config", "get", "host", "-g"), false, "glab",
                workingDirectory);
        String host = out.exitCode() == 0 ? out.stdout().trim() : "";
        return host.isEmpty() ? DEFAULT_HOST : host;
    }

    /** {@code glab} or {@code command}, as {@code ProviderStatus.source}. */
    public String source() {
        return source;
    }

    public boolean isGlab() {
        return glab != null;
    }

    /** The source for messages, e.g. in "the GitLab token from glab is not accepted". */
    public String describe() {
        return isGlab() ? "glab" : "the configured token command";
    }

    /** The token for the next call: for glab, refreshed first when it is about to expire. */
    public String tokenForCall() {
        if (isGlab()) {
            Instant expiry = glabExpiry();
            if (expiry != null && expiry.isBefore(clock.instant().plus(REFRESH_MARGIN))) {
                refreshGlab();
            }
        }
        return readToken();
    }

    /**
     * GitLab refused the token: for glab one refresh through glab; for a command nothing, since
     * {@link #readToken()} runs the command again anyway.
     */
    public void refreshAfterRejection() {
        if (isGlab()) {
            refreshGlab();
        }
    }

    /** Reads the token now; {@link NoTokenException} when the source prints none. */
    public String readToken() {
        if (isGlab()) {
            Output out = runOrFail(List.of(glab, "config", "get", "token", "--host", host), false, "glab",
                    workingDirectory);
            String token = out.exitCode() == 0 ? out.stdout().trim() : "";
            if (token.isEmpty()) {
                // The token may live in the OS keyring, where `config get` does not see it (M3).
                // glab prints its auth status on stderr, so both streams are read.
                Output status = runOrFail(
                        List.of(glab, "auth", "status", "--hostname", host, "--show-token"), true, "glab",
                        workingDirectory);
                token = tokenFromAuthStatus(status.stdout());
            }
            if (token == null || token.isEmpty()) {
                throw new NoTokenException("glab is not logged in to " + host + " (it printed no token)");
            }
            if (!isToken(token)) {
                throw new NoTokenException("glab printed something other than a token for " + host
                        + " (expected one line of visible ASCII without spaces)");
            }
            return token;
        }
        Output out = runOrFail(command, false, "the token command", workingDirectory);
        if (out.exitCode() != 0) {
            log.warn("The GitLab token command ({}) exited with {}", command.getFirst(), out.exitCode());
            throw new NoTokenException("the token command exited with " + out.exitCode());
        }
        String token = out.stdout().trim();
        if (token.isEmpty()) {
            throw new NoTokenException("the token command printed no token");
        }
        if (!isToken(token)) {
            throw new NoTokenException("the token command printed something other than a token"
                    + " (expected exactly one line of visible ASCII without spaces)");
        }
        return token;
    }

    /**
     * One line of visible, non-space ASCII ({@code !} to {@code ~}): anything else cannot be a
     * token, and would also break the {@code Authorization} header (whose error text could echo it).
     */
    static boolean isToken(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '!' || c > '~') {
                return false;
            }
        }
        return true;
    }

    /**
     * The token in {@code glab auth status --show-token} output, a line like
     * {@code   ✓ Token found: <token>}: the one word after the colon of a line mentioning "Token".
     * Masked values ({@code ****}) and multi-word values (e.g. "Token scopes: ...") are skipped.
     */
    static String tokenFromAuthStatus(String output) {
        for (String line : output.split("\\R")) {
            int at = line.indexOf("Token");
            if (at < 0) {
                continue;
            }
            int colon = line.indexOf(':', at);
            if (colon < 0) {
                continue;
            }
            String[] words = line.substring(colon + 1).trim().split("\\s+");
            if (words.length != 1) {
                continue;
            }
            String word = words[words.length - 1];
            if (!word.isEmpty() && !word.contains("*")) {
                return word;
            }
        }
        return null;
    }

    private Instant glabExpiry() {
        Output out = runOrFail(List.of(glab, "config", "get", "oauth2_expiry_date", "--host", host), false, "glab",
                workingDirectory);
        String value = out.exitCode() == 0 ? out.stdout().trim() : "";
        if (value.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException e) {
            try {
                return Instant.parse(value);
            } catch (DateTimeParseException again) {
                log.warn("glab's oauth2_expiry_date for {} is not ISO-8601 - not refreshing ahead of time", host);
                return null;
            }
        }
    }

    private void refreshGlab() {
        Output out = runOrFail(List.of(glab, "api", "user", "--hostname", host), false, "glab", workingDirectory);
        if (out.exitCode() != 0) {
            log.warn("glab api user --hostname {} exited with {} - glab may not have refreshed its token",
                    host, out.exitCode());
        }
    }

    /** A command's exit code and stdout; toString leaves the output out, it may be a token. */
    record Output(int exitCode, String stdout) {
        @Override
        public String toString() {
            return "Output[exitCode=" + exitCode + "]";
        }
    }

    private static Output runOrFail(List<String> argv, boolean mergeStderr, String what, Path workingDirectory) {
        try {
            return run(argv, mergeStderr, workingDirectory);
        } catch (IOException e) {
            log.warn("Could not run {} ({}): {}", what, argv.getFirst(), e.getMessage());
            throw new NoTokenException(what + " could not be run (" + argv.getFirst() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException("interrupted while running " + what);
        }
    }

    /** Runs argv without a shell in {@code workingDirectory}; stdin closed, stderr discarded unless merged. */
    static Output run(List<String> argv, boolean mergeStderr, Path workingDirectory)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(argv).directory(workingDirectory.toFile());
        if (mergeStderr) {
            builder.redirectErrorStream(true);
        } else {
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        }
        Process process = builder.start();
        process.getOutputStream().close();
        InputStream stdout = process.getInputStream();
        FutureTask<byte[]> reader = new FutureTask<>(stdout::readAllBytes);
        Thread.ofVirtual().start(reader);
        if (!process.waitFor(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            throw new IOException("timed out after " + COMMAND_TIMEOUT.toSeconds() + " s");
        }
        try {
            byte[] bytes = reader.get(5, TimeUnit.SECONDS);
            return new Output(process.exitValue(), new String(bytes, StandardCharsets.UTF_8));
        } catch (ExecutionException e) {
            throw new IOException("could not read its output", e.getCause());
        } catch (TimeoutException e) {
            reader.cancel(true);
            throw new IOException("its output did not end");
        }
    }
}
