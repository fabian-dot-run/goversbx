package run.fabian.daemon.networkaccess.application;

import run.fabian.daemon.networkaccess.api.NetworkAccessApi;
import run.fabian.daemon.networkaccess.api.NetworkAccessListener;
import run.fabian.daemon.networkaccess.api.NetworkAccessRequestView;
import run.fabian.daemon.networkaccess.api.RequestStatus;
import run.fabian.daemon.networkaccess.application.port.RequestRepository;
import run.fabian.daemon.networkaccess.application.port.SbxPolicyPort;
import run.fabian.daemon.networkaccess.domain.AlreadyDecidedException;
import run.fabian.daemon.networkaccess.domain.HostValidation;
import run.fabian.daemon.networkaccess.domain.InvalidHostException;
import run.fabian.daemon.networkaccess.domain.LocalTargetGuard;
import run.fabian.daemon.networkaccess.domain.NetworkAccessRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Application service for the {@code networkaccess} bounded context. Implements
 * {@link NetworkAccessApi} (the cross-context published surface) and additionally exposes
 * admin-only use cases (list/approve/deny) for the in-context web adapter.
 */
public final class NetworkAccessService implements NetworkAccessApi {

    private static final Logger log = LoggerFactory.getLogger(NetworkAccessService.class);

    private final RequestRepository repository;
    private final SbxPolicyPort sbxPolicyPort;
    private final int selfAdminPort;
    private final List<NetworkAccessListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * @param selfAdminPort the daemon's own admin port, which a sandbox must never be able to get
     *     opened to itself through goversbx (threat-model F3); {@code -1} for "no admin port".
     */
    public NetworkAccessService(RequestRepository repository, SbxPolicyPort sbxPolicyPort, int selfAdminPort) {
        this.repository = repository;
        this.sbxPolicyPort = sbxPolicyPort;
        this.selfAdminPort = selfAdminPort;
    }

    /** Without an admin port to guard (tests of the request flow itself). */
    public NetworkAccessService(RequestRepository repository, SbxPolicyPort sbxPolicyPort) {
        this(repository, sbxPolicyPort, -1);
    }

    @Override
    public Optional<String> hostRejectionReason(String host) {
        String reason = HostValidation.rejectionReason(host);
        if (reason == null && selfAdminPort >= 0) {
            reason = LocalTargetGuard.rejectionReason(host, selfAdminPort);
        }
        return Optional.ofNullable(reason);
    }

    @Override
    public NetworkAccessRequestView createRequest(String sandboxName, String host, String reason) {
        requireAcceptable(host);
        NetworkAccessRequest request = new NetworkAccessRequest(UUID.randomUUID(), sandboxName, host, reason, Instant.now());
        repository.add(request);
        NetworkAccessRequestView view = NetworkAccessRequestView.from(request);
        publish(listener -> listener.requestCreated(view));
        return view;
    }

    @Override
    public Optional<NetworkAccessRequestView> awaitDecision(UUID requestId, Duration timeout) {
        NetworkAccessRequest request = repository.awaitDecision(requestId, timeout);
        return Optional.ofNullable(request).map(NetworkAccessRequestView::from);
    }

    @Override
    public Optional<NetworkAccessRequestView> getStatus(UUID requestId) {
        return repository.findById(requestId).map(NetworkAccessRequestView::from);
    }

    public List<NetworkAccessRequestView> list(RequestStatus statusFilter) {
        return repository.findAll().stream()
                .filter(r -> statusFilter == null || r.getStatus() == statusFilter)
                .sorted(Comparator.comparing(NetworkAccessRequest::getRequestedAt).reversed())
                .map(NetworkAccessRequestView::from)
                .toList();
    }

    public NetworkAccessRequestView approve(UUID requestId, String decidedBy) {
        NetworkAccessRequest request = requireRequest(requestId);
        if (request.getStatus() != RequestStatus.PENDING) {
            throw new AlreadyDecidedException("Request " + requestId + " was already " + request.getStatus());
        }
        SbxPolicyPort.Result result = sbxPolicyPort.allowNetwork(request.getSandboxName(), request.getHost());
        request.approve(decidedBy, result.applied(), result.output());
        return decided(request);
    }

    @Override
    public NetworkAccessRequestView allowHost(String sandbox, String host, String reason) {
        requireAcceptable(host);
        SbxPolicyPort.Result result = sbxPolicyPort.allowNetwork(sandbox, host);
        NetworkAccessRequest request = NetworkAccessRequest.preApproved(
                UUID.randomUUID(), sandbox, host, reason, "goversbx", result.applied(), result.output());
        repository.add(request);
        return decided(request);
    }

    public NetworkAccessRequestView deny(UUID requestId, String decidedBy) {
        NetworkAccessRequest request = requireRequest(requestId);
        request.deny(decidedBy);
        return decided(request);
    }

    /** Registers a listener for request lifecycle events; the returned handle removes it again. */
    public Runnable subscribe(NetworkAccessListener listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private void requireAcceptable(String host) {
        Optional<String> rejection = hostRejectionReason(host);
        if (rejection.isPresent()) {
            throw new InvalidHostException(rejection.get());
        }
    }

    private NetworkAccessRequestView decided(NetworkAccessRequest request) {
        repository.notifyDecided(request.getId());
        NetworkAccessRequestView view = NetworkAccessRequestView.from(request);
        publish(listener -> listener.requestDecided(view));
        return view;
    }

    private void publish(Consumer<NetworkAccessListener> event) {
        for (NetworkAccessListener listener : listeners) {
            try {
                event.accept(listener);
            } catch (RuntimeException e) {
                log.warn("Network-access listener failed", e);
            }
        }
    }

    private NetworkAccessRequest requireRequest(UUID requestId) {
        return repository.findById(requestId)
                .orElseThrow(() -> new NoSuchElementException("Request " + requestId + " not found"));
    }
}
