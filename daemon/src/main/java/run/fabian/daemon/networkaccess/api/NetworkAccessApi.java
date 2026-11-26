package run.fabian.daemon.networkaccess.api;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * The only thing another bounded context ({@code mcp}) is allowed to depend on from
 * {@code networkaccess}. Admin-only operations (listing, approve, deny) are deliberately not
 * part of this published surface - they stay on the concrete application service, used directly
 * by the (same-context) admin web adapter.
 */
public interface NetworkAccessApi {

    /**
     * A reason the host is not acceptable to request a grant for, or empty if it's fine: threat-model
     * F2 (wildcards, URLs, IP literals, malformed names) and F3 (the daemon's own admin port on a
     * host-local alias). Lets a caller refuse a bad host with a clean message without reaching into
     * {@code networkaccess.domain}; {@link #createRequest} enforces the same rule
     * as an invariant regardless.
     */
    Optional<String> hostRejectionReason(String host);

    /** A request for one host; always pending until a human decides it. */
    NetworkAccessRequestView createRequest(String sandboxName, String host, String reason);

    Optional<NetworkAccessRequestView> awaitDecision(UUID requestId, Duration timeout);

    Optional<NetworkAccessRequestView> getStatus(UUID requestId);

    /**
     * Opens {@code host} for {@code sandbox} without asking a human, for a grant another context has
     * already had a human approve (e.g. {@code credentialaccess}: the provider host behind an approved
     * credential). Applies the sbx policy like an approval and records an already-APPROVED request
     * ({@code decidedBy = "goversbx"}, the given reason) so it shows in the decided history and is
     * published as decided. The host rules of {@link #hostRejectionReason} still apply: a rejected
     * host throws a {@code RuntimeException} carrying that reason and nothing is applied.
     */
    NetworkAccessRequestView allowHost(String sandbox, String host, String reason);
}
