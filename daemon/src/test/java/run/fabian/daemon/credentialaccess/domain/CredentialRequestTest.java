package run.fabian.daemon.credentialaccess.domain;

import org.junit.jupiter.api.Test;
import run.fabian.daemon.credentialaccess.api.CredentialRequestStatus;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** S2. */
class CredentialRequestTest {

    private static final Instant CREATED = Instant.parse("2026-11-24T10:00:00Z");
    private static final Instant NOW = CREATED.plusSeconds(60);
    private static final ResourceRef SHOP = new ResourceRef("acme/shop", ResourceKind.PROJECT, 1, "https://gitlab.com/acme/shop");

    private CredentialRequest pending() {
        return new CredentialRequest(UUID.randomUUID(), "sandbox-1", "id-1", "gitlab", SHOP,
                List.of("read_project", "push_code"), "deploy fix", 8, CREATED);
    }

    @Test
    void startsPending() {
        CredentialRequest request = pending();

        assertEquals(CredentialRequestStatus.PENDING, request.status());
        assertNull(request.granted());
    }

    @Test
    void approvesASubsetWithAnExpiry() {
        CredentialRequest request = pending();
        Instant expiresAt = NOW.plusSeconds(3600);

        request.approve(List.of("read_project"), expiresAt, "fabian", NOW);

        assertEquals(CredentialRequestStatus.APPROVED, request.status());
        assertEquals(List.of("read_project"), request.granted());
        assertEquals(expiresAt, request.grantedExpiresAt());
        assertEquals("fabian", request.decidedBy());
        assertEquals(NOW, request.decidedAt());
    }

    @Test
    void denies() {
        CredentialRequest request = pending();

        request.deny("fabian", NOW);

        assertEquals(CredentialRequestStatus.DENIED, request.status());
        assertEquals("fabian", request.decidedBy());
        assertNull(request.granted());
    }

    @Test
    void approvingASupersetThrowsAndStaysPending() {
        CredentialRequest request = pending();

        assertThrows(IllegalArgumentException.class,
                () -> request.approve(List.of("read_project", "download_code"), NOW.plusSeconds(3600), "fabian", NOW));
        assertEquals(CredentialRequestStatus.PENDING, request.status());
    }

    @Test
    void decidingTwiceThrows() {
        CredentialRequest approved = pending();
        approved.approve(List.of("read_project"), NOW.plusSeconds(3600), "fabian", NOW);
        CredentialRequest denied = pending();
        denied.deny("fabian", NOW);

        assertThrows(AlreadyDecidedException.class, () -> approved.deny("fabian", NOW));
        assertThrows(AlreadyDecidedException.class,
                () -> approved.approve(List.of("read_project"), NOW.plusSeconds(3600), "fabian", NOW));
        assertThrows(AlreadyDecidedException.class,
                () -> denied.approve(List.of("read_project"), NOW.plusSeconds(3600), "fabian", NOW));
    }

    @Test
    void aFailedAttemptIsRecordedAndStaysPending() {
        CredentialRequest request = pending();

        request.recordFailure("minting failed: 500");

        assertEquals(CredentialRequestStatus.PENDING, request.status());
        assertEquals("minting failed: 500", request.failure());
    }

    @Test
    void needsAtLeastOnePermission() {
        assertThrows(IllegalArgumentException.class, () -> new CredentialRequest(UUID.randomUUID(), "sandbox-1",
                "id-1", "gitlab", SHOP, List.of(), "reason", 8, CREATED));
    }
}
