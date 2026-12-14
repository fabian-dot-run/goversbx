package run.fabian.daemon.mcp.tool;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import run.fabian.daemon.credentialaccess.api.CategoryView;
import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.credentialaccess.api.CredentialRequestRejectedException;
import run.fabian.daemon.credentialaccess.api.PermissionView;
import run.fabian.daemon.credentialaccess.api.CredentialsUnavailableException;
import run.fabian.daemon.credentialaccess.api.ProviderView;
import run.fabian.daemon.credentialaccess.api.ResourceTypeView;
import run.fabian.daemon.mcp.McpContext;
import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static run.fabian.daemon.mcp.tool.CredentialToolSupport.error;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.stringArg;
import static run.fabian.daemon.mcp.tool.CredentialToolSupport.text;

/**
 * Browses the permission catalog level by level. Checks the sandbox identity like every credential
 * tool: each call runs the token source and calls GitLab with the user's token, which nobody but a
 * registered sandbox may trigger.
 */
public final class ListCredentialPermissionsTool {

    static final String NAME = "list_credential_permissions";
    static final int SEARCH_LIMIT = 20;

    private ListCredentialPermissionsTool() {
    }

    public static McpServerFeatures.SyncToolSpecification create(
            CredentialAccessApi api, SandboxIdentityApi sandboxIdentityApi) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("provider", stringProperty("Credential provider, e.g. gitlab. Omit to list providers."));
        properties.put("category", stringProperty("Category key from the provider level"));
        properties.put("resource", stringProperty("Resource type key from the category level"));
        properties.put("query", stringProperty("Search the provider's permissions by name, resource or description"));

        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", properties);

        McpSchema.Tool tool = McpSchema.Tool.builder(NAME, inputSchema)
                .description("""
                        Browse the permissions a credential can be requested with: no arguments lists \
                        providers; provider lists categories; +category lists resource types; +resource lists \
                        permissions. provider+query searches permissions. Use it to find the narrowest \
                        permissions before request_credential.""")
                .build();

        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> CredentialToolSupport.guarded(NAME, () -> handle(api,
                        sandboxIdentityApi, (String) exchange.transportContext().get(McpContext.SANDBOX_NAME_CONTEXT_KEY),
                        request.arguments())))
                .build();
    }

    private static Map<String, Object> stringProperty(String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "string");
        property.put("description", description);
        return property;
    }

    private static McpSchema.CallToolResult handle(CredentialAccessApi api, SandboxIdentityApi sandboxIdentityApi,
            String identityHeader, Map<String, Object> args) {
        Optional<SandboxRef> sandbox = CredentialToolSupport.resolveSandbox(sandboxIdentityApi, identityHeader);
        if (sandbox.isEmpty()) {
            return CredentialToolSupport.retryAnswer(NAME);
        }
        McpSchema.CallToolResult refused = CredentialToolSupport.refusal(sandboxIdentityApi, sandbox.get());
        if (refused != null) {
            return refused;
        }
        String provider = stringArg(args, "provider");
        String category = stringArg(args, "category");
        String resource = stringArg(args, "resource");
        String query = stringArg(args, "query");
        try {
            if (provider == null) {
                return text(providers(api.providers()));
            }
            if (query != null) {
                return text(search(provider, query, api.searchPermissions(provider, query, SEARCH_LIMIT)));
            }
            if (category == null) {
                return text(categories(provider, api.categories(provider)));
            }
            if (resource == null) {
                return text(resourceTypes(provider, category, api.resourceTypes(provider, category)));
            }
            return text(permissions(provider, category, resource, api.permissions(provider, category, resource)));
        } catch (CredentialRequestRejectedException | CredentialsUnavailableException e) {
            return error(e.getMessage());
        }
    }

    private static String providers(List<ProviderView> providers) {
        if (providers.isEmpty()) {
            return "No credential providers are configured.";
        }
        StringBuilder sb = new StringBuilder("Providers:\n");
        for (ProviderView p : providers) {
            sb.append("- ").append(p.name()).append(" (").append(p.instanceHost()).append(") ");
            sb.append(p.usable() ? "usable" : "not usable: " + p.problem());
            sb.append(", placeholder ").append(p.placeholder());
            if (p.apiUrl() != null) {
                sb.append(", API ").append(p.apiUrl());
            }
            sb.append('\n');
        }
        sb.append("Next: list_credential_permissions(provider=\"<name>\") for its categories, "
                + "or add query=\"...\" to search.");
        return sb.toString();
    }

    private static String categories(String provider, List<CategoryView> categories) {
        StringBuilder sb = new StringBuilder("Categories of ").append(provider).append(":\n");
        for (CategoryView c : categories) {
            sb.append("- ").append(c.key()).append(": ").append(c.name())
                    .append(" (").append(c.resourceCount()).append(" resource types)\n");
        }
        sb.append("Next: list_credential_permissions(provider=\"").append(provider)
                .append("\", category=\"<key>\").");
        return sb.toString();
    }

    private static String resourceTypes(String provider, String category, List<ResourceTypeView> types) {
        StringBuilder sb = new StringBuilder("Resource types in ").append(provider).append('/').append(category).append(":\n");
        for (ResourceTypeView t : types) {
            sb.append("- ").append(t.key()).append(": ").append(t.name());
            if (t.description() != null && !t.description().isBlank()) {
                sb.append(" - ").append(t.description());
            }
            sb.append('\n');
        }
        sb.append("Next: list_credential_permissions(provider=\"").append(provider).append("\", category=\"")
                .append(category).append("\", resource=\"<key>\").");
        return sb.toString();
    }

    private static String permissions(String provider, String category, String resource, List<PermissionView> permissions) {
        StringBuilder sb = new StringBuilder("Permissions for ").append(provider).append('/').append(category)
                .append('/').append(resource).append(":\n");
        appendPermissions(sb, permissions, false);
        sb.append("Next: request_credential(provider=\"").append(provider)
                .append("\", resource=\"<project or group path>\", permissions=[...], reason=\"...\").");
        return sb.toString();
    }

    private static String search(String provider, String query, List<PermissionView> permissions) {
        if (permissions.isEmpty()) {
            return "No " + provider + " permission matches '" + query + "'. Browse with list_credential_permissions(provider=\""
                    + provider + "\").";
        }
        StringBuilder sb = new StringBuilder("Permissions of ").append(provider).append(" matching '").append(query)
                .append("' (max ").append(SEARCH_LIMIT).append("):\n");
        appendPermissions(sb, permissions, true);
        sb.append("Next: request_credential(provider=\"").append(provider)
                .append("\", resource=\"<project or group path>\", permissions=[...], reason=\"...\").");
        return sb.toString();
    }

    private static void appendPermissions(StringBuilder sb, List<PermissionView> permissions, boolean withResource) {
        for (PermissionView p : permissions) {
            sb.append("- ").append(p.name());
            if (withResource) {
                sb.append(" [").append(p.categoryName()).append(" / ").append(p.resourceName()).append(']');
            }
            sb.append(": ").append(p.description())
                    .append(" (on ").append(String.join("/", p.grantableOn())).append(")\n");
        }
    }
}
