package run.fabian.daemon.mcp.tool;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.mcp.McpContext;
import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static run.fabian.daemon.mcp.tool.CredentialToolSupport.error;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.stringArg;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.text;

public final class CheckCredentialStatusTool {

    static final String NAME = "check_credential_status";

    private CheckCredentialStatusTool() {
    }

    public static McpServerFeatures.SyncToolSpecification create(
            CredentialAccessApi api, SandboxIdentityApi sandboxIdentityApi) {
        Map<String, Object> requestId = new LinkedHashMap<>();
        requestId.put("type", "string");
        requestId.put("description", "The requestId returned by request_credential");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("requestId", requestId);

        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", properties);
        inputSchema.put("required", List.of("requestId"));

        McpSchema.Tool tool = McpSchema.Tool.builder(NAME, inputSchema)
                .description("Check a credential request without waiting - use after request_credential "
                        + "returned 'pending'.")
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
        String raw = stringArg(args, "requestId");
        if (raw == null) {
            return error("'requestId' is required.");
        }
        UUID id;
        try {
            id = UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return error("'requestId' is not a valid id: " + raw);
        }

        Optional<SandboxRef> sandbox = CredentialToolSupport.resolveSandbox(sandboxIdentityApi, identityHeader);
        if (sandbox.isEmpty()) {
            return CredentialToolSupport.retryAnswer(NAME);
        }
        McpSchema.CallToolResult refused = CredentialToolSupport.refusal(sandboxIdentityApi, sandbox.get());
        if (refused != null) {
            return refused;
        }

        // Another sandbox's request - or another incarnation's of this name - is reported as unknown:
        // a sandbox only sees its own requests.
        return api.getStatus(id)
                .filter(view -> CredentialToolSupport.ownedBy(view, sandbox.get()))
                .map(view -> text(CredentialToolSupport.describe(view, api)))
                .orElseGet(() -> error("Unknown requestId: " + id));
    }
}
