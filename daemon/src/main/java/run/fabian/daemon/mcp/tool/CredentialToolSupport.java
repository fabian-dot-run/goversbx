package run.fabian.daemon.mcp.tool;

import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.credentialaccess.api.CredentialView;
import run.fabian.daemon.credentialaccess.api.PermissionView;
import run.fabian.daemon.credentialaccess.api.ScopeEntryView;
import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Argument parsing, identity resolution and answer texts shared by the credential tools. */
final class CredentialToolSupport {

    private static final Logger log = LoggerFactory.getLogger(CredentialToolSupport.class);

    private static final DateTimeFormatter EXPIRY = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm'Z'")
            .withZone(ZoneOffset.UTC);

    private CredentialToolSupport() {
    }

    static McpSchema.CallToolResult text(String text) {
        return McpSchema.CallToolResult.builder().addTextContent(text).build();
    }

    static McpSchema.CallToolResult error(String text) {
        return McpSchema.CallToolResult.builder().isError(true).addTextContent(text).build();
    }

    /**
     * Runs a tool handler; anything it did not turn into an answer itself becomes a generic error.
     * Its message is neither answered nor logged: it may come from anywhere (a JDK message can quote
     * the user's token), and the sandbox must never see it.
     */
    static McpSchema.CallToolResult guarded(String toolName, Supplier<McpSchema.CallToolResult> handler) {
        try {
            return handler.get();
        } catch (RuntimeException e) {
            log.warn("{} failed unexpectedly: {}", toolName, e.getClass().getName());
            return error(toolName + " failed unexpectedly in the goversbx daemon. Try again later; if it keeps"
                    + " failing, tell the user to check the goversbx daemon log on the host.");
        }
    }

    /**
     * Resolves the identity header: an unresolvable value
     * triggers registration and the caller answers {@link #retryAnswer(String)}. The result names
     * the sandbox incarnation (a credential belongs to one, not to a name).
     */
    static Optional<SandboxRef> resolveSandbox(SandboxIdentityApi sandboxIdentityApi, String identityHeader) {
        Optional<SandboxRef> resolved = sandboxIdentityApi.resolveSandbox(identityHeader);
        if (resolved.isEmpty()) {
            // Not inside this call: the load would wait for the call, and the call for the load.
            sandboxIdentityApi.requestRegistration();
        }
        return resolved;
    }

    /** Whether a request belongs to this sandbox: same name, and not another incarnation of it. */
    static boolean ownedBy(CredentialRequestView request, SandboxRef sandbox) {
        return sandbox.name().equals(request.sandbox())
                && (sandbox.id() == null || request.sandboxId() == null || sandbox.id().equals(request.sandboxId()));
    }

    static McpSchema.CallToolResult retryAnswer(String toolName) {
        return text("This sandbox's identity isn't registered with the daemon yet - "
                + "registering it now. Please retry " + toolName + " in a few seconds. "
                + "If you still get this answer after about three retries, stop retrying: the daemon "
                + "is reachable but could not register this sandbox with sbx (a sandbox in dynamic MCP mode "
                + "is not served) - tell the user to check the goversbx dashboard or daemon log on the host.");
    }

    /**
     * The answer to a call that resolved to {@code sandbox} but must be refused all the same (its
     * registration is attached to another sandbox, or it left static MCP mode), or null when the
     * call may proceed. Every tool that acts for a sandbox asks this before doing anything.
     */
    static McpSchema.CallToolResult refusal(SandboxIdentityApi sandboxIdentityApi, SandboxRef sandbox) {
        return sandboxIdentityApi.refusalFor(sandbox)
                .map(reason -> McpSchema.CallToolResult.builder().isError(true).addTextContent(reason).build())
                .orElse(null);
    }

    static String stringArg(Map<String, Object> args, String name) {
        Object value = args == null ? null : args.get(name);
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }

    static List<String> stringListArg(Map<String, Object> args, String name) {
        Object value = args == null ? null : args.get(name);
        List<String> out = new ArrayList<>();
        if (value instanceof Iterable<?> items) {
            for (Object item : items) {
                if (item != null && !item.toString().isBlank()) {
                    out.add(item.toString().trim());
                }
            }
        } else if (value instanceof String s) {
            for (String part : s.split(",")) {
                if (!part.isBlank()) {
                    out.add(part.trim());
                }
            }
        }
        return out;
    }

    static int intArg(Map<String, Object> args, String name, int defaultValue) {
        Object value = args == null ? null : args.get(name);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String string) {
            try {
                return Integer.parseInt(string.trim());
            } catch (NumberFormatException ignored) {
                // fall through to default
            }
        }
        return defaultValue;
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    static String displayName(String provider) {
        if ("gitlab".equals(provider)) {
            return "GitLab";
        }
        return provider == null || provider.isEmpty() ? "" : Character.toUpperCase(provider.charAt(0)) + provider.substring(1);
    }

    static String expiry(Instant instant) {
        return instant == null ? "unknown" : EXPIRY.format(instant);
    }

    static String scope(List<ScopeEntryView> scope) {
        if (scope == null || scope.isEmpty()) {
            return "nothing";
        }
        StringBuilder sb = new StringBuilder();
        for (ScopeEntryView entry : scope) {
            if (!sb.isEmpty()) {
                sb.append("; ");
            }
            sb.append(entry.resource().path()).append(": ").append(String.join(", ", entry.permissions()));
        }
        return sb.toString();
    }

    /**
     * How to use the placeholder. The API URL comes from the provider ({@code apiUrl}, with port and
     * path); without one (the credential is on another instance than the provider's now) that part
     * is left out. git needs nothing: the kit's credential helper answers oauth2 + placeholder.
     */
    static String usage(CredentialView credential) {
        String p = credential.placeholder();
        String api = "API calls with \"PRIVATE-TOKEN: " + p + "\" or \"Authorization: Bearer " + p + "\"";
        String instance = "https://" + credential.instanceHost();
        if (credential.apiUrl() != null) {
            api += " to " + credential.apiUrl();
            instance = credential.apiUrl().replaceFirst("/api/v4/?$", "");
        }
        return "Use the placeholder " + p + " as the token: " + api + "; git over HTTPS works with plain "
                + instance + "/... URLs (the sandbox's git asks with username oauth2 and the placeholder)"
                + " - never put the placeholder into a remote URL.";
    }

    /** Approved text for a credential the sandbox holds (granted now or already held). */
    static String approved(CredentialView credential) {
        return "Approved - this sandbox's " + displayName(credential.provider()) + " credential now covers "
                + scope(credential.scope()) + " until " + expiry(credential.expiresAt()) + ". " + usage(credential);
    }

    /** One of the three answers for a request; the Approved one reads the sandbox's current credential. */
    static String describe(CredentialRequestView r, CredentialAccessApi api) {
        List<String> requested = r.requested() == null ? List.of()
                : r.requested().stream().map(PermissionView::name).toList();
        String resourcePath = r.resource() == null ? "?" : r.resource().path();
        return switch (r.status()) {
            case PENDING -> "Still pending - no human decision yet. Check back later with "
                    + "check_credential_status(requestId=\"" + r.id() + "\").";
            case DENIED -> "Denied - the " + displayName(r.provider()) + " credential was not extended ("
                    + resourcePath + ": " + String.join(", ", requested)
                    + "). Nothing changed for this sandbox. requestId=" + r.id();
            case APPROVED -> {
                CredentialView credential = api.credentialsOf(r.sandbox(), r.sandboxId()).stream()
                        .filter(c -> r.provider().equals(c.provider()))
                        .findFirst()
                        .orElse(r.current());
                StringBuilder sb = new StringBuilder();
                if (credential == null) {
                    sb.append("Approved - granted ").append(resourcePath).append(": ")
                            .append(String.join(", ", r.granted() == null ? requested : r.granted()))
                            .append(" until ").append(expiry(r.grantedExpiresAt()))
                            .append(", but this sandbox holds no active credential any more.");
                } else {
                    sb.append(approved(credential));
                }
                if (r.granted() != null) {
                    Set<String> left = new LinkedHashSet<>(requested);
                    left.removeAll(r.granted());
                    if (!left.isEmpty()) {
                        sb.append(" Not granted (left out by the human): ").append(resourcePath).append(": ")
                                .append(String.join(", ", left)).append('.');
                    }
                }
                sb.append(" requestId=").append(r.id());
                yield sb.toString();
            }
        };
    }
}
