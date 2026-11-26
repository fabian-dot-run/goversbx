package run.fabian.daemon.credentialaccess.adapter.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.router.JavalinDefaultRoutingApi;
import run.fabian.daemon.credentialaccess.api.CredentialRequestStatus;
import run.fabian.daemon.credentialaccess.application.ApprovalFailedException;
import run.fabian.daemon.credentialaccess.application.CredentialAccessService;
import run.fabian.daemon.credentialaccess.application.ExpiryChoiceRequiredException;
import run.fabian.daemon.credentialaccess.application.port.ProviderException;
import run.fabian.daemon.credentialaccess.application.port.ProviderStatus;
import run.fabian.daemon.credentialaccess.domain.AlreadyDecidedException;
import run.fabian.daemon.networkaccess.adapter.web.JsonSupport;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Operator-facing credential routes: list, approve (a subset, an expiry) and deny credential
 * requests, list credentials, and the one-time provider setup. Mounted only on the token-gated
 * loopback admin listener. Errors are mapped inside each handler (not with global exception
 * handlers, which the network routes already own): bad input 400, unknown id 404, decided twice
 * 409 (an approval without an expiry that would extend held rights: 409 with
 * {@code code: "decide-in-dashboard"}), a failed mint/attach 502 - the request then stays pending.
 */
public final class CredentialAdminController {

    /** The 409 {@code code} of an approval that needs an explicitly chosen expiry. */
    static final String DECIDE_IN_DASHBOARD = "decide-in-dashboard";

    private final CredentialAccessService service;

    public CredentialAdminController(CredentialAccessService service) {
        this.service = service;
    }

    public void registerRoutes(JavalinDefaultRoutingApi routes) {
        routes.get("/api/credential-requests", mapped(ctx -> {
            String statusParam = ctx.queryParam("status");
            CredentialRequestStatus filter = statusParam == null || statusParam.isBlank()
                    ? null
                    : CredentialRequestStatus.valueOf(statusParam.trim().toUpperCase());
            ctx.json(service.list(filter));
        }));

        routes.post("/api/credential-requests/{id}/approve", mapped(ctx -> {
            UUID id = parseId(ctx.pathParam("id"));
            JsonNode body = body(ctx);
            ctx.json(service.approve(id, permissions(body), expiresAt(body), decidedBy(body)));
        }));

        routes.post("/api/credential-requests/{id}/deny", mapped(ctx -> {
            UUID id = parseId(ctx.pathParam("id"));
            ctx.json(service.deny(id, decidedBy(body(ctx))));
        }));

        routes.get("/api/credentials", mapped(ctx -> ctx.json(service.credentials())));

        routes.get("/api/providers/{provider}", mapped(ctx ->
                ctx.json(service.providerStatus(ctx.pathParam("provider")))));

        routes.post("/api/providers/{provider}", mapped(ctx -> {
            JsonNode body = body(ctx);
            String url = requiredText(body, "url");
            String tokenCommand = requiredText(body, "tokenCommand");
            ProviderStatus status = service.configureProvider(ctx.pathParam("provider"), url, tokenCommand);
            ctx.status(status.usable() ? 200 : 400).json(status);
        }));
    }

    private static Handler mapped(Handler handler) {
        return ctx -> {
            try {
                handler.handle(ctx);
            } catch (IllegalArgumentException | DateTimeParseException e) {
                error(ctx, 400, e.getMessage(), "bad request");
            } catch (NoSuchElementException e) {
                error(ctx, 404, e.getMessage(), "not found");
            } catch (AlreadyDecidedException e) {
                error(ctx, 409, e.getMessage(), "already decided");
            } catch (ExpiryChoiceRequiredException e) {
                // Not "decided elsewhere": the notification shows this, so it is marked apart.
                ctx.status(409).json(Map.of("error", e.getMessage(), "code", DECIDE_IN_DASHBOARD));
            } catch (ApprovalFailedException | ProviderException e) {
                error(ctx, 502, e.getMessage(), "the provider call failed");
            }
        };
    }

    private static void error(Context ctx, int status, String message, String fallback) {
        ctx.status(status).json(Map.of("error", message == null || message.isBlank() ? fallback : message));
    }

    private static UUID parseId(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid id");
        }
    }

    /** The JSON body as a tree (no reflection on our side); an empty body is an empty object. */
    private static JsonNode body(Context ctx) {
        String raw = ctx.body();
        if (raw.isBlank()) {
            return JsonSupport.MAPPER.createObjectNode();
        }
        try {
            JsonNode node = JsonSupport.MAPPER.readTree(raw);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("the body must be a JSON object");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("the body is not valid JSON");
        }
    }

    /** {@code null} when absent: the service then grants everything requested. */
    private static List<String> permissions(JsonNode body) {
        JsonNode node = body.get("permissions");
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("permissions must be a list of permission names");
        }
        List<String> names = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new IllegalArgumentException("permissions must be a list of permission names");
            }
            names.add(item.asText());
        }
        return names;
    }

    /** {@code null} when absent: the service then applies the default expiry. */
    private static Instant expiresAt(JsonNode body) {
        JsonNode node = body.get("expiresAt");
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException("expiresAt must be an ISO-8601 instant");
        }
        try {
            return Instant.parse(node.asText());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("expiresAt must be an ISO-8601 instant, e.g. 2026-11-24T23:10:00Z");
        }
    }

    private static String decidedBy(JsonNode body) {
        JsonNode node = body.get("decidedBy");
        return node == null || node.isNull() ? null : node.asText();
    }

    private static String requiredText(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return node.asText().trim();
    }
}
