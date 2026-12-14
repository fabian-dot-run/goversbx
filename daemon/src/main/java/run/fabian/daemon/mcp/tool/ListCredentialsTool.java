package run.fabian.daemon.mcp.tool;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.credentialaccess.api.CredentialView;
import run.fabian.daemon.mcp.McpContext;
import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static run.fabian.daemon.mcp.tool.CredentialToolSupport.text;

public final class ListCredentialsTool {

    static final String NAME = "list_credentials";

    private ListCredentialsTool() {
    }

    public static McpServerFeatures.SyncToolSpecification create(
            CredentialAccessApi api, SandboxIdentityApi sandboxIdentityApi) {
        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", new LinkedHashMap<>());

        McpSchema.Tool tool = McpSchema.Tool.builder(NAME, inputSchema)
                .description("List the credentials this sandbox holds now: provider, resources with permissions, "
                        + "expiry and the placeholder to use as the token.")
                .build();

        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> CredentialToolSupport.guarded(NAME, () -> handle(api,
                        sandboxIdentityApi, (String) exchange.transportContext().get(McpContext.SANDBOX_NAME_CONTEXT_KEY))))
                .build();
    }

    private static McpSchema.CallToolResult handle(CredentialAccessApi api, SandboxIdentityApi sandboxIdentityApi,
            String identityHeader) {
        Optional<SandboxRef> sandbox = CredentialToolSupport.resolveSandbox(sandboxIdentityApi, identityHeader);
        if (sandbox.isEmpty()) {
            return CredentialToolSupport.retryAnswer(NAME);
        }
        McpSchema.CallToolResult refused = CredentialToolSupport.refusal(sandboxIdentityApi, sandbox.get());
        if (refused != null) {
            return refused;
        }
        List<CredentialView> credentials = api.credentialsOf(sandbox.get().name(), sandbox.get().id());
        if (credentials.isEmpty()) {
            return text("This sandbox holds no credentials. Request one with request_credential.");
        }
        StringBuilder sb = new StringBuilder();
        for (CredentialView c : credentials) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(CredentialToolSupport.displayName(c.provider())).append(" (").append(c.instanceHost())
                    .append("): ").append(CredentialToolSupport.scope(c.scope()))
                    .append(" until ").append(CredentialToolSupport.expiry(c.expiresAt()))
                    .append(". ").append(CredentialToolSupport.usage(c));
        }
        return text(sb.toString());
    }
}
