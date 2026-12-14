package run.fabian.daemon.mcp.tool;

import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SetupReport;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The one tool of the shared anchor registration {@code goversbx} (epic 0006, P3). The anchor
 * carries no identity, so this tool acts for nobody: it only makes the daemon register the running
 * sandboxes it can serve. Each of those then gets its own registration, and the real tools appear
 * in its gateway. The answer gives counts, never the names of other sandboxes.
 */
public final class SetupTool {

    public static final String NAME = "goversbx_setup";

    private SetupTool() {
    }

    public static McpServerFeatures.SyncToolSpecification create(SandboxIdentityApi sandboxIdentityApi) {
        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", new LinkedHashMap<String, Object>());

        McpSchema.Tool tool = McpSchema.Tool.builder(NAME, inputSchema)
                .description("""
                        Call this once when request_network_access and the other goversbx tools are missing \
                        from your tool list: it registers this sandbox with the goversbx daemon on the host, \
                        and the tools appear a moment later. Takes no arguments and changes nothing else.""")
                .build();

        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> McpSchema.CallToolResult.builder()
                        .addTextContent(describe(sandboxIdentityApi.registerAnyUnregisteredSandboxes()))
                        .build())
                .build();
    }

    static String describe(SetupReport report) {
        StringBuilder text = new StringBuilder();
        if (report.registeredNow() > 0) {
            text.append("Registered ").append(report.registeredNow()).append(" sandbox(es) just now. ");
        } else {
            text.append("No sandbox was waiting for registration. ");
        }
        if (report.notServed() > 0) {
            text.append(report.notServed()).append(" running sandbox(es) cannot be served. ");
        }
        text.append("If this sandbox is served, request_network_access and the other goversbx tools are in your tool list "
                + "now or within a few seconds - look again before you answer. If they are still missing after that, this "
                + "sandbox is not served, most likely because it is in dynamic MCP mode: goversbx serves only sandboxes in "
                + "static MCP mode, and sbx fixes the mode when a sandbox is created. Then stop retrying and tell the user "
                + "that the goversbx dashboard on the host shows the reason, and that the usual fix is to remove this "
                + "sandbox on the host and create it again with `goversbx run`.");
        return text.toString();
    }
}
