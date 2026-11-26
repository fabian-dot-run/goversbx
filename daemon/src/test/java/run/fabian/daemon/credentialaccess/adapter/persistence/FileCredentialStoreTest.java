package run.fabian.daemon.credentialaccess.adapter.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import run.fabian.daemon.credentialaccess.application.port.CredentialStore.Saved;
import run.fabian.daemon.credentialaccess.application.port.CredentialStoreException;
import run.fabian.daemon.credentialaccess.domain.CredentialState;
import run.fabian.daemon.credentialaccess.domain.PendingRevoke;
import run.fabian.daemon.credentialaccess.domain.ResourceKind;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.SandboxCredential;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileCredentialStoreTest {

    private static final PendingRevoke PENDING = new PendingRevoke("gitlab", "gitlab.example.com", 990);

    @TempDir
    Path dir;

    private static SandboxCredential credential() {
        ResourceRef project = new ResourceRef("group/app", ResourceKind.PROJECT, 42, "https://gitlab.example.com/group/app");
        ResourceRef group = new ResourceRef("group", ResourceKind.GROUP, 7, "https://gitlab.example.com/groups/group");
        Scope scope = Scope.of(project, List.of("read_repository", "write_repository")).plus(group, List.of("read_api"));
        return new SandboxCredential("sb-a", "id-a", "gitlab", "gitlab.example.com", scope,
                Instant.parse("2026-11-25T10:15:30Z"), 991, 3, CredentialState.ACTIVE);
    }

    private static Saved saved(SandboxCredential... credentials) {
        return new Saved(List.of(credentials), List.of());
    }

    @Test
    void roundTripsCredentialsAndPendingRevokesThroughTheFile() throws IOException {
        Path file = dir.resolve("state").resolve("credentials.json");
        SandboxCredential credential = credential();

        new FileCredentialStore(file).save(new Saved(List.of(credential), List.of(PENDING)));

        Saved loaded = new FileCredentialStore(file).load();
        assertEquals(List.of(credential), loaded.credentials());
        assertEquals("id-a", loaded.credentials().getFirst().sandboxId());
        assertEquals(List.of(PENDING), loaded.pendingRevokes());
        // ResourceRef equality is by kind+id; check the descriptive fields survive too.
        assertEquals(credential.scope().entries().keySet().stream().map(ResourceRef::path).toList(),
                loaded.credentials().getFirst().scope().entries().keySet().stream().map(ResourceRef::path).toList());
        String json = Files.readString(file);
        assertTrue(json.contains("\"version\" : 1"), json);
        assertTrue(json.contains("\"expiresAt\" : \"2026-11-25T10:15:30Z\""), json);
        try (var files = Files.list(file.getParent())) {
            assertEquals(List.of(file), files.toList());
        }
    }

    @Test
    void aFileFromBeforeSandboxIdsAndPendingRevokesStillLoads() throws IOException {
        Path file = dir.resolve("credentials.json");
        Files.writeString(file, """
                {"version":1,"credentials":[{"sandbox":"sb-a","provider":"gitlab","instanceHost":"gitlab.example.com",
                 "expiresAt":"2026-11-25T10:15:30Z","tokenId":991,"generation":3,"state":"ACTIVE",
                 "scope":[{"path":"group/app","kind":"PROJECT","id":42,"permissions":["read_repository"]}]}]}""");

        Saved loaded = new FileCredentialStore(file).load();

        assertEquals(1, loaded.credentials().size());
        assertNull(loaded.credentials().getFirst().sandboxId(), "an old entry's incarnation is unknown");
        assertEquals(991, loaded.credentials().getFirst().tokenId());
        assertEquals(List.of(), loaded.pendingRevokes());
    }

    @Test
    void missingFileLoadsEmpty() {
        assertEquals(Saved.empty(), new FileCredentialStore(dir.resolve("credentials.json")).load());
    }

    @Test
    void malformedFileLoadsEmpty() throws IOException {
        Path file = dir.resolve("credentials.json");
        Files.writeString(file, "{not json");
        assertEquals(Saved.empty(), new FileCredentialStore(file).load());

        Files.writeString(file, "{\"version\":1,\"credentials\":[{\"sandbox\":\"sb\"}]}");
        assertEquals(Saved.empty(), new FileCredentialStore(file).load());
    }

    @Test
    void aMalformedEntryIsSkippedAndTheOthersStay() throws IOException {
        Path file = dir.resolve("credentials.json");
        new FileCredentialStore(file).save(new Saved(List.of(credential()), List.of(PENDING)));
        String good = Files.readString(file);
        // a second entry with an unknown state and one without a sandbox, around the good one;
        // pending revokes without a provider or token id
        String mixed = good.replaceFirst("\"credentials\" : \\[",
                "\"credentials\" : [ {\"sandbox\":\"sb-b\",\"provider\":\"gitlab\",\"expiresAt\":\"2026-11-25T10:15:30Z\","
                        + "\"state\":\"SOMETHING\"}, {\"provider\":\"gitlab\"}, ")
                .replaceFirst("\"pendingRevokes\" : \\[",
                        "\"pendingRevokes\" : [ {\"tokenId\":5}, {\"provider\":\"gitlab\",\"tokenId\":\"x\"}, ");
        Files.writeString(file, mixed);

        assertEquals(new Saved(List.of(credential()), List.of(PENDING)), new FileCredentialStore(file).load(), mixed);
    }

    @Test
    void aFailedSaveThrowsAndLeavesNoTempFile() throws IOException {
        Path file = dir.resolve("credentials.json");
        Files.createDirectories(file.resolve("in-the-way"));   // the move over a non-empty directory fails

        CredentialStoreException failure = assertThrows(CredentialStoreException.class,
                () -> new FileCredentialStore(file).save(saved(credential())));

        assertTrue(failure.getMessage().contains("could not save"), failure.getMessage());
        try (var files = Files.list(dir)) {
            assertEquals(List.of(file), files.toList());
        }
    }

    @Test
    void fileIsOwnerReadWriteOnly() throws IOException {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path file = dir.resolve("credentials.json");

        new FileCredentialStore(file).save(saved(credential()));

        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file));
    }
}
