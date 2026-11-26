package run.fabian.daemon.credentialaccess.adapter.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import run.fabian.daemon.credentialaccess.application.port.CredentialStore;
import run.fabian.daemon.credentialaccess.application.port.CredentialStoreException;
import run.fabian.daemon.credentialaccess.domain.CredentialState;
import run.fabian.daemon.credentialaccess.domain.PendingRevoke;
import run.fabian.daemon.credentialaccess.domain.ResourceKind;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.SandboxCredential;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * {@link CredentialStore} backed by one JSON file in the daemon's state directory:
 *
 * <pre>{"version":1,"credentials":[{"sandbox":..,"sandboxId":..,"provider":..,"instanceHost":..,
 *   "expiresAt":"ISO","tokenId":..,"generation":..,"state":"ACTIVE","scope":[{"path":..,"kind":"PROJECT",
 *   "id":..,"webUrl":..,"permissions":[..]}]}],
 *  "pendingRevokes":[{"provider":..,"instanceHost":..,"tokenId":..}]}</pre>
 *
 * <p>Token ids only - never a token value. Written to a temp file then atomically moved over the real
 * one, owner read/write only; a failed write throws and leaves the previous file intact. Jackson tree
 * model (no reflection on our types). {@code sandboxId} and {@code pendingRevokes} came later: a file
 * without them loads (unknown id, nothing pending). A malformed file is logged and treated as empty; a
 * malformed entry is logged and skipped on its own, so one bad entry does not drop (and the next save
 * overwrite) the token ids of every other one.
 */
public final class FileCredentialStore implements CredentialStore {

    private static final Logger log = LoggerFactory.getLogger(FileCredentialStore.class);
    private static final int VERSION = 1;

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();

    public FileCredentialStore(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    @Override
    public Saved load() {
        if (!Files.exists(file)) {
            return Saved.empty();
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            if (root == null || !root.isObject()) {
                log.warn("Credential file {} is not a JSON object - starting without saved credentials", file);
                return Saved.empty();
            }
            int version = root.path("version").asInt(-1);
            if (version != VERSION) {
                log.warn("Credential file {} has unsupported version {} - starting without saved credentials", file, version);
                return Saved.empty();
            }
            List<SandboxCredential> credentials = readEach(root.path("credentials"), "credential",
                    FileCredentialStore::readCredential);
            List<PendingRevoke> pendingRevokes = readEach(root.path("pendingRevokes"), "pending revoke",
                    FileCredentialStore::readPendingRevoke);
            log.info("Loaded {} sandbox credential(s) and {} pending revoke(s) from {}", credentials.size(),
                    pendingRevokes.size(), file);
            return new Saved(credentials, pendingRevokes);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not read the credential file {} - starting without saved credentials", file, e);
            return Saved.empty();
        }
    }

    private <T> List<T> readEach(JsonNode array, String what, Function<JsonNode, T> reader) {
        List<T> entries = new ArrayList<>();
        int index = 0;
        for (JsonNode node : array) {
            try {
                entries.add(reader.apply(node));
            } catch (RuntimeException e) {
                log.warn("Skipping malformed {} entry {} in {}: {}", what, index, file, e.getMessage());
            }
            index++;
        }
        return entries;
    }

    private static SandboxCredential readCredential(JsonNode node) {
        Map<ResourceRef, Set<String>> entries = new LinkedHashMap<>();
        for (JsonNode entry : node.path("scope")) {
            ResourceRef ref = new ResourceRef(
                    requiredText(entry, "path"),
                    ResourceKind.valueOf(requiredText(entry, "kind")),
                    entry.path("id").asLong(),
                    optionalText(entry, "webUrl"));
            Set<String> permissions = new TreeSet<>();
            for (JsonNode permission : entry.path("permissions")) {
                permissions.add(permission.asText());
            }
            entries.put(ref, permissions);
        }
        return new SandboxCredential(
                requiredText(node, "sandbox"),
                optionalText(node, "sandboxId"),
                requiredText(node, "provider"),
                optionalText(node, "instanceHost"),
                new Scope(entries),
                Instant.parse(requiredText(node, "expiresAt")),
                node.path("tokenId").asLong(),
                node.path("generation").asInt(),
                CredentialState.valueOf(requiredText(node, "state")));
    }

    private static PendingRevoke readPendingRevoke(JsonNode node) {
        JsonNode tokenId = node.path("tokenId");
        if (!tokenId.canConvertToLong()) {
            throw new IllegalArgumentException("missing field tokenId");
        }
        return new PendingRevoke(requiredText(node, "provider"), optionalText(node, "instanceHost"), tokenId.asLong());
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual()) {
            throw new IllegalArgumentException("missing field " + field);
        }
        return value.asText();
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    /** @throws CredentialStoreException the file could not be written; the previous one is intact */
    @Override
    public void save(Saved state) {
        ObjectNode root = mapper.createObjectNode();
        root.put("version", VERSION);
        ArrayNode array = root.putArray("credentials");
        for (SandboxCredential credential : state.credentials()) {
            ObjectNode node = array.addObject();
            node.put("sandbox", credential.sandbox());
            node.put("sandboxId", credential.sandboxId());
            node.put("provider", credential.provider());
            node.put("instanceHost", credential.instanceHost());
            node.put("expiresAt", credential.expiresAt().toString());
            node.put("tokenId", credential.tokenId());
            node.put("generation", credential.generation());
            node.put("state", credential.state().name());
            ArrayNode scope = node.putArray("scope");
            credential.scope().entries().forEach((ref, permissions) -> {
                ObjectNode entry = scope.addObject();
                entry.put("path", ref.path());
                entry.put("kind", ref.kind().name());
                entry.put("id", ref.id());
                entry.put("webUrl", ref.webUrl());
                ArrayNode names = entry.putArray("permissions");
                new TreeSet<>(permissions).forEach(names::add);
            });
        }
        ArrayNode pending = root.putArray("pendingRevokes");
        for (PendingRevoke revoke : state.pendingRevokes()) {
            ObjectNode node = pending.addObject();
            node.put("provider", revoke.provider());
            node.put("instanceHost", revoke.instanceHost());
            node.put("tokenId", revoke.tokenId());
        }

        Path temp = null;
        try {
            Path dir = file.toAbsolutePath().getParent();
            Files.createDirectories(dir);
            temp = Files.createTempFile(dir, file.getFileName() + ".", ".tmp");
            trySetOwnerOnly(temp);
            Files.writeString(temp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                    StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            trySetOwnerOnly(file);
        } catch (IOException | RuntimeException e) {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
            throw new CredentialStoreException("could not save the credentials to " + file + " ("
                    + e.getClass().getSimpleName() + ")", e);
        }
    }

    private static void trySetOwnerOnly(Path path) {
        try {
            Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException e) {
            // Non-POSIX filesystem; the state dir is already user-scoped, so this is best-effort.
        }
    }
}
