package run.fabian.daemon.credentialaccess.adapter.sbx;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import run.fabian.daemon.credentialaccess.application.port.SecretOperationException;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs the adapter against a fake {@code sbx} shell script that records argv, stdin and its directory. */
class SbxCliSandboxSecretAdapterTest {

    @TempDir
    Path dir;

    private Path state() throws IOException {
        return Files.createDirectories(dir.resolve("state"));
    }

    private Path fakeSbx(int exitCode) throws IOException {
        return fakeSbx("exit " + exitCode + "\n");
    }

    private Path fakeSbx(String tail) throws IOException {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path script = dir.resolve("sbx");
        Files.writeString(script, "#!/bin/sh\n"
                + "printf '%s\\n' \"$*\" > '" + dir.resolve("argv") + "'\n"
                + "pwd -P > '" + dir.resolve("cwd") + "'\n"
                + "cat > '" + dir.resolve("stdin") + "'\n"
                + tail);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    @Test
    void attachPassesTheValueOnStdinNotArgv() throws IOException {
        Path sbx = fakeSbx(0);

        new SbxCliSandboxSecretAdapter(sbx.toString(), state())
                .attach("sb", "gitlab.example.com", "GITLAB_TOKEN", "goversbx-gitlab-token-placeholder-v1", "glpat-secret");

        String argv = Files.readString(dir.resolve("argv")).trim();
        assertEquals("secret set-custom --sandbox sb --host gitlab.example.com --env GITLAB_TOKEN"
                + " --placeholder goversbx-gitlab-token-placeholder-v1 --value-stdin --no-input", argv);
        assertFalse(argv.contains("glpat-secret"));
        assertEquals("glpat-secret", Files.readString(dir.resolve("stdin")));
    }

    @Test
    void sbxRunsInTheGivenWorkingDirectory() throws IOException {
        Path sbx = fakeSbx(0);
        Path state = state();

        new SbxCliSandboxSecretAdapter(sbx.toString(), state).detach("sb", "goversbx-gitlab-token-placeholder-v1");

        assertEquals(state.toRealPath().toString(), Files.readString(dir.resolve("cwd")).trim());
    }

    @Test
    void detachRemovesByPlaceholder() throws IOException {
        Path sbx = fakeSbx(0);

        new SbxCliSandboxSecretAdapter(sbx.toString(), state()).detach("sb", "goversbx-gitlab-token-placeholder-v1");

        assertEquals("secret rm --sandbox sb --placeholder goversbx-gitlab-token-placeholder-v1 --force --no-input",
                Files.readString(dir.resolve("argv")).trim());
    }

    @Test
    void nonZeroExitFailsWithoutTheValue() throws IOException {
        Path sbx = fakeSbx(3);

        SecretOperationException e = assertThrows(SecretOperationException.class,
                () -> new SbxCliSandboxSecretAdapter(sbx.toString(), state())
                        .attach("sb", "gitlab.example.com", "GITLAB_TOKEN", "placeholder", "glpat-secret"));

        assertEquals("sbx secret set-custom failed (exit 3)", e.getMessage());
    }

    @Test
    void aHungSbxIsKilledAfterTheTimeout() throws IOException {
        Path sbx = fakeSbx("exec sleep 60\n");
        SbxCliSandboxSecretAdapter adapter = new SbxCliSandboxSecretAdapter(sbx.toString(), state(), Duration.ofSeconds(1));

        SecretOperationException e = assertTimeoutPreemptively(Duration.ofSeconds(15), () -> assertThrows(
                SecretOperationException.class, () -> adapter.detach("sb", "placeholder")));

        assertTrue(e.getMessage().contains("timed out after 1 s"), e.getMessage());
    }
}
