package run.fabian.daemon.admin;

import io.javalin.http.sse.SseClient;
import io.javalin.router.JavalinDefaultRoutingApi;
import run.fabian.daemon.credentialaccess.api.CredentialAccessListener;
import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.credentialaccess.api.CredentialView;
import run.fabian.daemon.credentialaccess.application.CredentialAccessService;
import run.fabian.daemon.networkaccess.adapter.web.JsonSupport;
import run.fabian.daemon.networkaccess.api.NetworkAccessListener;
import run.fabian.daemon.networkaccess.api.NetworkAccessRequestView;
import run.fabian.daemon.networkaccess.application.NetworkAccessService;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Server-sent events for the admin UI, one stream for every context: {@code created} and
 * {@code decided} for network requests, {@code credential-created}, {@code credential-decided} and
 * {@code credential-changed} for credential requests and credentials, each carrying the view as
 * JSON. Lets the UI update live and raise browser notifications for new requests. Mounted only on
 * the token-gated loopback admin listener.
 */
public final class AdminEventStream {

    private final NetworkAccessService networkAccess;
    private final CredentialAccessService credentialAccess;
    private final AtomicInteger connectedClients = new AtomicInteger();

    public AdminEventStream(NetworkAccessService networkAccess, CredentialAccessService credentialAccess) {
        this.networkAccess = networkAccess;
        this.credentialAccess = credentialAccess;
    }

    public void registerRoutes(JavalinDefaultRoutingApi routes) {
        routes.sse("/api/events", client -> {
            client.keepAlive();
            Runnable unsubscribeNetwork = networkAccess.subscribe(new NetworkForwarder(client));
            Runnable unsubscribeCredential = credentialAccess.subscribe(new CredentialForwarder(client));
            connectedClients.incrementAndGet();
            client.onClose(() -> {
                unsubscribeNetwork.run();
                unsubscribeCredential.run();
                connectedClients.decrementAndGet();
            });
            // Confirms the subscription, so a client knows it won't miss events from here on.
            send(client, "ready", "{}");
        });
    }

    /**
     * Whether at least one dashboard is currently connected to the event stream - i.e. a dashboard
     * tab is open and listening. Used by {@code DashboardAutoOpener} to decide whether to open one.
     */
    public boolean hasConnectedClients() {
        return connectedClients.get() > 0;
    }

    private record NetworkForwarder(SseClient client) implements NetworkAccessListener {

        @Override
        public void requestCreated(NetworkAccessRequestView request) {
            send(client, "created", toJson(request));
        }

        @Override
        public void requestDecided(NetworkAccessRequestView request) {
            send(client, "decided", toJson(request));
        }
    }

    private record CredentialForwarder(SseClient client) implements CredentialAccessListener {

        @Override
        public void requestCreated(CredentialRequestView request) {
            send(client, "credential-created", toJson(request));
        }

        @Override
        public void requestDecided(CredentialRequestView request) {
            send(client, "credential-decided", toJson(request));
        }

        @Override
        public void credentialChanged(CredentialView credential) {
            send(client, "credential-changed", toJson(credential));
        }
    }

    // Writes from different request threads must not interleave on one stream.
    private static void send(SseClient client, String event, String json) {
        synchronized (client) {
            if (!client.terminated()) {
                client.sendEvent(event, json, null);   // Javalin 7: sendEvent(event, data, id)
            }
        }
    }

    private static String toJson(Object view) {
        try {
            return JsonSupport.MAPPER.writeValueAsString(view);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialize " + view.getClass().getSimpleName(), e);
        }
    }
}
