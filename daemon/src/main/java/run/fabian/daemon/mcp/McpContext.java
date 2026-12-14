package run.fabian.daemon.mcp;

import run.fabian.daemon.credentialaccess.api.CredentialAccessApi;
import run.fabian.daemon.mcp.tool.CheckCredentialStatusTool;
import run.fabian.daemon.mcp.tool.CheckNetworkAccessStatusTool;
import run.fabian.daemon.mcp.tool.ListCredentialPermissionsTool;
import run.fabian.daemon.mcp.tool.ListCredentialsTool;
import run.fabian.daemon.mcp.tool.RequestCredentialTool;
import run.fabian.daemon.mcp.tool.RequestNetworkAccessTool;
import run.fabian.daemon.mcp.tool.SetupTool;
import run.fabian.daemon.networkaccess.api.NetworkAccessApi;
import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.Map;

/**
 * The {@code mcp} bounded context: pure protocol translation between the MCP HTTP transport and
 * {@link NetworkAccessApi}. It has no domain of its own by design. Must never reach into
 * {@code networkaccess.domain}/{@code .application}/{@code .adapter} - only {@code .api}.
 */
public final class McpContext {

    /**
     * Header the sbx MCP gateway adds, on the host, to calls through a sandbox's own registration
     * {@code goversbx-<sandbox>}; its value is that registration's header secret.
     */
    public static final String SANDBOX_NAME_HEADER = "X-Goversbx-Sandbox-Name";
    /**
     * Key the raw identity header value is published under in
     * {@link io.modelcontextprotocol.server.McpSyncServerExchange#transportContext()}. This is the
     * sandbox's secret identity token, not a sandbox name - a tool resolves it to a sandbox via
     * {@link run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi#resolveSandbox(String)}
     * and must never trust it as a name directly.
     */
    public static final String SANDBOX_NAME_CONTEXT_KEY = "sandboxName";
    /** Path of the anchor endpoint; `goversbx setup` writes it into the user defaults. */
    public static final String SETUP_ENDPOINT = "/mcp/setup";
    private static final String VERSION = "0.8.0";

    private final HttpServletStreamableServerTransportProvider servlet;
    private final McpSyncServer server;
    private final HttpServletStreamableServerTransportProvider setupServlet;
    private final McpSyncServer setupServer;

    private McpContext(HttpServletStreamableServerTransportProvider servlet, McpSyncServer server,
            HttpServletStreamableServerTransportProvider setupServlet, McpSyncServer setupServer) {
        this.servlet = servlet;
        this.server = server;
        this.setupServlet = setupServlet;
        this.setupServer = setupServer;
    }

    public static McpContext build(NetworkAccessApi networkAccessApi, SandboxIdentityApi sandboxIdentityApi,
            CredentialAccessApi credentialAccessApi) {
        McpJsonMapper jsonMapper = new JacksonMcpJsonMapperSupplier().get();

        HttpServletStreamableServerTransportProvider servlet = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(jsonMapper)
                .mcpEndpoint("/mcp")
                .contextExtractor(request -> McpTransportContext.create(Map.of(
                        SANDBOX_NAME_CONTEXT_KEY, firstNonBlank(request.getHeader(SANDBOX_NAME_HEADER), "unknown-sandbox"))))
                .build();

        McpSyncServer server = McpServer.sync(servlet)
                .serverInfo("goversbx-network", VERSION)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                .tools(
                        RequestNetworkAccessTool.create(networkAccessApi, sandboxIdentityApi),
                        CheckNetworkAccessStatusTool.create(networkAccessApi),
                        ListCredentialPermissionsTool.create(credentialAccessApi, sandboxIdentityApi),
                        RequestCredentialTool.create(credentialAccessApi, sandboxIdentityApi),
                        CheckCredentialStatusTool.create(credentialAccessApi, sandboxIdentityApi),
                        ListCredentialsTool.create(credentialAccessApi, sandboxIdentityApi))
                .build();

        // The shared anchor registration (`goversbx` in the user defaults) points here: no identity,
        // one tool whose name collides with none of the real ones (the gateway refuses collisions).
        HttpServletStreamableServerTransportProvider setupServlet = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(jsonMapper)
                .mcpEndpoint(SETUP_ENDPOINT)
                .build();
        McpSyncServer setupServer = McpServer.sync(setupServlet)
                .serverInfo("goversbx-setup", VERSION)
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                .tools(SetupTool.create(sandboxIdentityApi))
                .build();

        return new McpContext(servlet, server, setupServlet, setupServer);
    }

    /** The raw servlet to mount into the sandbox-facing Jetty instance (e.g. at "/mcp/*"). */
    public jakarta.servlet.http.HttpServlet servlet() {
        return new HeaderFlushingServlet(servlet);
    }

    /** The anchor's servlet, to mount at {@code SETUP_ENDPOINT + "/*"} - the longer mapping wins over "/mcp/*". */
    public jakarta.servlet.http.HttpServlet setupServlet() {
        return new HeaderFlushingServlet(setupServlet);
    }

    public void close() {
        server.closeGracefully();
        setupServer.closeGracefully();
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
