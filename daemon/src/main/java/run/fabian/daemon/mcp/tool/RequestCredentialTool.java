package run.fabian.daemon.mcp.tool;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.credentialaccess.api.CredentialRequestOutcome;
import run.fabian.daemon.credentialaccess.api.CredentialRequestRejectedException;
import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.credentialaccess.api.CredentialsUnavailableException;
import run.fabian.daemon.mcp.McpContext;
import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static run.fabian.daemon.mcp.tool.CredentialToolSupport.clamp;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.error;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.intArg;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.stringArg;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.stringListArg;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.text;

public final class RequestCredentialTool {

    static final String NAME = "request_credential";

    private RequestCredentialTool() {
    }

    public static McpServerFeatures.SyncToolSpecification create(
            CredentialAccessApi api, SandboxIdentityApi sandboxIdentityApi) {
        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("type", "string");
        provider.put("description", "Credential provider, e.g. gitlab");

        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("type", "string");
        resource.put("description", "Project path (acme/shop) or group path (acme)");

        Map<String, Object> permissions = new LinkedHashMap<>();
        permissions.put("type", "array");
        permissions.put("items", Map.of("type", "string"));
        permissions.put("description", "Catalog permission names, e.g. [\"read_project\", \"push_code\"]");

        Map<String, Object> reason = new LinkedHashMap<>();
        reason.put("type", "string");
        reason.put("description", "Why the credential is needed - shown to the human approver (at most "
                + CredentialAccessApi.MAX_REASON_LENGTH + " characters)");

        Map<String, Object> expires = new LinkedHashMap<>();
        expires.put("type", "integer");
        expires.put("minimum", 1);
        expires.put("maximum", 168);
        expires.put("default", 8);
        expires.put("description", "How long the credential should stay valid, in hours");

        Map<String, Object> timeout = new LinkedHashMap<>();
        timeout.put("type", "integer");
        timeout.put("minimum", 1);
        timeout.put("maximum", 120);
        timeout.put("default", 25);
        timeout.put("description", "How long to wait for a human decision before returning 'pending'. "
                + "Keep it below your MCP client's own request timeout (some clients give up after 30 s)");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("provider", provider);
        properties.put("resource", resource);
        properties.put("permissions", permissions);
        properties.put("reason", reason);
        properties.put("expiresInHours", expires);
        properties.put("timeoutSeconds", timeout);

        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", properties);
        inputSchema.put("required", List.of("provider", "resource", "permissions", "reason"));

        McpSchema.Tool tool = McpSchema.Tool.builder(NAME, inputSchema)
                .description("""
                        Request a scoped credential (e.g. a GitLab token) for this sandbox; a human approves or \
                        denies it. First find the narrowest permissions with list_credential_permissions and \
                        request only what the task needs now. The sandbox only ever sees a placeholder, never \
                        the token. Returns once decided, or after timeoutSeconds as pending - then call \
                        check_credential_status with the requestId.""")
                .build();

        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> CredentialToolSupport.guarded(NAME, () -> handle(api,
                        sandboxIdentityApi, (String) exchange.transportContext().get(McpContext.SANDBOX_NAME_CONTEXT_KEY),
                        request.arguments())))
                .build();
    }

    private static McpSchema.CallToolResult handle(CredentialAccessApi api, SandboxIdentityApi sandboxIdentityApi,
            String identityHeader, Map<String, Object> args) {
        String provider = stringArg(args, "provider");
        String resource = stringArg(args, "resource");
        List<String> permissions = stringListArg(args, "permissions");
        String reason = stringArg(args, "reason");
        int expiresInHours = clamp(intArg(args, "expiresInHours", 8), 1, 168);
        int timeoutSeconds = clamp(intArg(args, "timeoutSeconds", 25), 1, 120);

        if (provider == null || resource == null || permissions.isEmpty() || reason == null) {
            return error("'provider', 'resource', 'permissions' (non-empty) and 'reason' are required.");
        }

        Optional<SandboxRef> sandbox = CredentialToolSupport.resolveSandbox(sandboxIdentityApi, identityHeader);
        if (sandbox.isEmpty()) {
            return CredentialToolSupport.retryAnswer(NAME);
        }
        McpSchema.CallToolResult refused = CredentialToolSupport.refusal(sandboxIdentityApi, sandbox.get());
        if (refused != null) {
            return refused;
        }

        try {
            CredentialRequestOutcome outcome = api.request(
                    sandbox.get().name(), sandbox.get().id(), provider, resource, permissions, reason, expiresInHours);
            if (outcome.alreadyHeld() != null) {
                return text(CredentialToolSupport.approved(outcome.alreadyHeld())
                        + " (Already held - no request was needed.)");
            }
            CredentialRequestView created = outcome.request();
            CredentialRequestView result = api.awaitDecision(created.id(), Duration.ofSeconds(timeoutSeconds))
                    .orElse(created);
            return text(CredentialToolSupport.describe(result, api));
        } catch (CredentialRequestRejectedException | CredentialsUnavailableException e) {
            return error(e.getMessage());
        }
    }
}
