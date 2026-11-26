package run.fabian.daemon.credentialaccess.adapter.sbx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import run.fabian.daemon.credentialaccess.application.port.SandboxSecretPort;
import run.fabian.daemon.credentialaccess.application.port.SecretOperationException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@link SandboxSecretPort} on the sbx CLI. The value goes to {@code sbx secret set-custom} on stdin,
 * never as an argument (argv is visible to every process of the host user) and never into a log
 * line or exception message. No dry-run mode: credential requests are refused in dry-run upstream.
 * sbx runs in the daemon's state dir and is killed after {@link #COMMAND_TIMEOUT}: a hung call must
 * not hold the sandbox's lock (and with it the expiry of every credential) forever.
 */
public final class SbxCliSandboxSecretAdapter implements SandboxSecretPort {

    private static final Logger log = LoggerFactory.getLogger(SbxCliSandboxSecretAdapter.class);

    static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);

    private final String sbxBinary;
    private final Path workingDirectory;
    private final Duration timeout;

    public SbxCliSandboxSecretAdapter(String sbxBinary, Path workingDirectory) {
        this(sbxBinary, workingDirectory, COMMAND_TIMEOUT);
    }

    SbxCliSandboxSecretAdapter(String sbxBinary, Path workingDirectory, Duration timeout) {
        this.sbxBinary = sbxBinary;
        this.workingDirectory = workingDirectory;
        this.timeout = timeout;
    }

    @Override
    public void attach(String sandbox, String host, String envVar, String placeholder, String value) {
        run("set-custom", sandbox, value, List.of(
                sbxBinary, "secret", "set-custom",
                "--sandbox", sandbox,
                "--host", host,
                "--env", envVar,
                "--placeholder", placeholder,
                "--value-stdin",
                "--no-input"));
        log.info("sbx secret set-custom registered sandbox={} host={} env={}", sandbox, host, envVar);
    }

    @Override
    public void detach(String sandbox, String placeholder) {
        run("rm", sandbox, null, List.of(
                sbxBinary, "secret", "rm",
                "--sandbox", sandbox,
                "--placeholder", placeholder,
                "--force",
                "--no-input"));
        log.info("sbx secret rm removed placeholder secret for sandbox={}", sandbox);
    }

    private void run(String operation, String sandbox, String stdinValue, List<String> command) {
        int exitCode;
        String output;
        try {
            Process process = new ProcessBuilder(command)
                    .directory(workingDirectory.toFile())
                    .redirectErrorStream(true)
                    .start();
            InputStream stdout = process.getInputStream();
            FutureTask<byte[]> reader = new FutureTask<>(stdout::readAllBytes);
            Thread.ofVirtual().start(reader);
            try (OutputStream stdin = process.getOutputStream()) {
                if (stdinValue != null) {
                    stdin.write(stdinValue.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                // sbx exited (or closed stdin) before reading the value; its exit code tells.
            }
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                reader.cancel(true);
                log.error("sbx secret {} for sandbox={} did not finish within {} s - killed", operation, sandbox,
                        timeout.toSeconds());
                throw new SecretOperationException("sbx secret " + operation + " timed out after "
                        + timeout.toSeconds() + " s");
            }
            exitCode = process.exitValue();
            output = readOutput(reader);
        } catch (IOException e) {
            // The exception text is about the binary/process, never the value.
            log.error("Failed to invoke sbx secret {} for sandbox={}", operation, sandbox, e);
            throw new SecretOperationException("sbx secret " + operation + " could not be run: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SecretOperationException("sbx secret " + operation + " was interrupted");
        }
        if (exitCode != 0) {
            // sbx does not echo stdin, so its output cannot carry the value.
            log.warn("sbx secret {} failed (exit {}) for sandbox={}: {}", operation, exitCode, sandbox, output);
            throw new SecretOperationException("sbx secret " + operation + " failed (exit " + exitCode + ")");
        }
    }

    /** sbx's output once it exited; a child that keeps the pipe open does not block us. */
    private static String readOutput(FutureTask<byte[]> reader) throws InterruptedException {
        try {
            return new String(reader.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8).strip();
        } catch (ExecutionException e) {
            return "(output unreadable)";
        } catch (TimeoutException e) {
            reader.cancel(true);
            return "(output did not end)";
        }
    }
}
