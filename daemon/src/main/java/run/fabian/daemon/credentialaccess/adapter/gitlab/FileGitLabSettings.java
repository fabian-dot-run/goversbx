package run.fabian.daemon.credentialaccess.adapter.gitlab;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

/**
 * The GitLab setup the dashboard saved: {@code ~/.config/goversbx/gitlab.properties} with {@code url}
 * and {@code tokenCommand}. When the file is present it wins over the {@code glab} default.
 *
 * <p>The file holds the <em>command</em> that prints the token, never a token. It is still written
 * owner-read/write only, through a temp file in the same directory that is then moved over the real
 * one, so a crash mid-write leaves the previous setup intact.
 */
public final class FileGitLabSettings {

    private static final Logger log = LoggerFactory.getLogger(FileGitLabSettings.class);

    /**
     * @param tokenCommand the command line that prints the token; it is split on whitespace into an
     *                     argv list and run without a shell, so no quoting, pipes or variables
     */
    public record Settings(String url, String tokenCommand) {
    }

    private final Path file;

    public FileGitLabSettings(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    /** The saved setup; empty when there is no file or it lacks {@code url} or {@code tokenCommand}. */
    public Optional<Settings> load() {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Could not read the GitLab setup in {} - ignoring it", file, e);
            return Optional.empty();
        }
        String url = trimToNull(properties.getProperty("url"));
        String tokenCommand = trimToNull(properties.getProperty("tokenCommand"));
        if (url == null || tokenCommand == null) {
            log.warn("The GitLab setup in {} needs both url and tokenCommand - ignoring it", file);
            return Optional.empty();
        }
        return Optional.of(new Settings(url, tokenCommand));
    }

    /** Writes the setup (owner-only, temp + rename); {@link UncheckedIOException} if that fails. */
    public void save(Settings settings) {
        Properties properties = new Properties();
        properties.setProperty("url", settings.url());
        properties.setProperty("tokenCommand", settings.tokenCommand());
        Path temp = null;
        try {
            StringWriter content = new StringWriter();
            properties.store(content, "goversbx GitLab setup, written by the dashboard");
            Path dir = file.toAbsolutePath().getParent();
            Files.createDirectories(dir);
            temp = Files.createTempFile(dir, file.getFileName() + ".", ".tmp");
            trySetOwnerOnly(temp);
            Files.writeString(temp, content.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            trySetOwnerOnly(file);
        } catch (IOException e) {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
            throw new UncheckedIOException("could not write " + file, e);
        }
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static void trySetOwnerOnly(Path path) {
        try {
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException e) {
            // Non-POSIX filesystem; the directory is user-scoped, so this is best-effort.
        }
    }
}
