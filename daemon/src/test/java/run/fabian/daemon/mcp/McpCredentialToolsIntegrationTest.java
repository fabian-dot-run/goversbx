package run.fabian.daemon.mcp;

import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.junit.jupiter.api.Test;
import run.fabian.daemon.networkaccess.adapter.persistence.InMemoryRequestRepository;
import run.fabian.daemon.networkaccess.adapter.sbx.SbxCliPolicyAdapter;
import run.fabian.daemon.networkaccess.application.NetworkAccessService;
import run.fabian.daemon.sandboxidentity.api.SandboxIdentityApi;
import run.fabian.daemon.sandboxidentity.api.SandboxRef;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The credential tools over the real MCP HTTP endpoint, driven by the SDK's sync client. */
class McpCredentialToolsIntegrationTest {

    private static final String SANDBOX = "test-sandbox";

    private final StubCredentialAccessApi credentials = new StubCredentialAccessApi();

    @Test
    void listsTheCredentialTools() {
        run(identity(Optional.of(SANDBOX), null), client -> {
            List<String> names = client.listTools().tools().stream().map(McpSchema.Tool::name).toList();
            assertTrue(names.containsAll(List.of("list_credential_permissions", "request_credential",
                    "check_credential_status", "list_credentials")), names.toString());
        });
    }

    @Test
    void walksThePermissionCatalogLevelByLevel() {
        run(identity(Optional.of(SANDBOX), null), client -> {
            String providers = text(call(client, "list_credential_permissions", Map.of()));
            assertTrue(providers.contains("gitlab (gitlab.com)"), providers);
            assertTrue(providers.contains(StubCredentialAccessApi.PLACEHOLDER), providers);

            String categories = text(call(client, "list_credential_permissions", Map.of("provider", "gitlab")));
            assertTrue(categories.contains("code: Code"), categories);

            String types = text(call(client, "list_credential_permissions",
                    Map.of("provider", "gitlab", "category", "code")));
            assertTrue(types.contains("Repository contents"), types);

            String permissions = text(call(client, "list_credential_permissions",
                    Map.of("provider", "gitlab", "category", "code", "resource", "code")));
            assertTrue(permissions.contains("push_code: Push commits (on project/group)"), permissions);

            String search = text(call(client, "list_credential_permissions", Map.of("provider", "gitlab", "query", "read")));
            assertTrue(search.contains("read_project"), search);

            McpSchema.CallToolResult unknown = call(client, "list_credential_permissions", Map.of("provider", "github"));
            assertEquals(Boolean.TRUE, unknown.isError());
            assertTrue(text(unknown).contains("valid: gitlab"));
        });
    }

    @Test
    void answersApprovedAtOnceWhenAlreadyHeld() {
        credentials.hold(SANDBOX, List.of("read_project", "push_code"));
        run(identity(Optional.of(SANDBOX), null), client -> {
            String answer = text(call(client, "request_credential", Map.of("provider", "gitlab",
                    "resource", "acme/shop", "permissions", List.of("read_project"), "reason", "read it")));
            assertTrue(answer.startsWith("Approved"), answer);
            assertTrue(answer.contains("acme/shop: read_project, push_code"), answer);
            assertTrue(answer.contains(StubCredentialAccessApi.PLACEHOLDER), answer);
            assertTrue(credentials.pendingId().isEmpty());
        });
    }

    @Test
    void waitsForTheHumanAndAnswersApprovedWithScopeAndPlaceholder() throws Exception {
        ExecutorService approver = Executors.newSingleThreadExecutor();
        try {
            run(identity(Optional.of(SANDBOX), null), client -> {
                approver.submit(() -> credentials.approve(pollForPending(), List.of("read_project")));

                String answer = text(call(client, "request_credential", Map.of("provider", "gitlab",
                        "resource", "acme/shop", "permissions", List.of("read_project", "push_code"),
                        "reason", "ship it", "timeoutSeconds", 10)));

                assertTrue(answer.startsWith("Approved"), answer);
                assertTrue(answer.contains("acme/shop: read_project until 2026-11-24T23:10Z"), answer);
                assertTrue(answer.contains(StubCredentialAccessApi.PLACEHOLDER), answer);
                assertTrue(answer.contains("https://gitlab.com/api/v4"), answer);
                assertTrue(answer.contains("username oauth2"), answer);
                assertTrue(answer.contains("Not granted"), answer);
                assertTrue(answer.contains("push_code"), answer);

                String held = text(call(client, "list_credentials", Map.of()));
                assertTrue(held.contains("acme/shop: read_project"), held);
            });
        } finally {
            approver.shutdownNow();
            approver.awaitTermination(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void pendingRequestCanBeCheckedLater() {
        run(identity(Optional.of(SANDBOX), null), client -> {
            String pending = text(call(client, "request_credential", Map.of("provider", "gitlab",
                    "resource", "acme/shop", "permissions", List.of("push_code"), "reason", "x", "timeoutSeconds", 1)));
            assertTrue(pending.startsWith("Still pending"), pending);

            UUID id = credentials.pendingId().orElseThrow();
            credentials.deny(id);
            String denied = text(call(client, "check_credential_status", Map.of("requestId", id.toString())));
            assertTrue(denied.startsWith("Denied"), denied);

            McpSchema.CallToolResult unknown = call(client, "check_credential_status",
                    Map.of("requestId", UUID.randomUUID().toString()));
            assertEquals(Boolean.TRUE, unknown.isError());
        });
    }

    @Test
    void rejectedRequestIsAToolError() {
        run(identity(Optional.of(SANDBOX), null), client -> {
            McpSchema.CallToolResult result = call(client, "request_credential", Map.of("provider", "gitlab",
                    "resource", "acme/shop", "permissions", List.of("delete_everything"), "reason", "x"));
            assertEquals(Boolean.TRUE, result.isError());
            assertTrue(text(result).contains("unknown permission 'delete_everything'"));
        });
    }

    @Test
    void unregisteredSandboxIsAskedToRetryAndNothingIsRequested() {
        AtomicBoolean registered = new AtomicBoolean();
        run(identity(Optional.empty(), registered), client -> {
            McpSchema.CallToolResult result = call(client, "request_credential", Map.of("provider", "gitlab",
                    "resource", "acme/shop", "permissions", List.of("push_code"), "reason", "x"));
            assertFalse(Boolean.TRUE.equals(result.isError()));
            assertTrue(text(result).contains("Please retry request_credential"), text(result));
        });
        assertTrue(registered.get());
        assertEquals(0, credentials.requestCalls.get());
    }

    @Test
    void listCredentialPermissionsChecksTheIdentityToo() {
        AtomicBoolean registered = new AtomicBoolean();
        run(identity(Optional.empty(), registered), client -> {
            McpSchema.CallToolResult result = call(client, "list_credential_permissions", Map.of("provider", "gitlab"));
            assertFalse(Boolean.TRUE.equals(result.isError()));
            assertTrue(text(result).contains("Please retry list_credential_permissions"), text(result));
        });
        assertTrue(registered.get());
        assertEquals(0, credentials.providerCalls.get());
    }

    @Test
    void anUnexpectedExceptionIsAGenericErrorWithoutItsMessage() {
        credentials.unexpected = new IllegalArgumentException("invalid header value: Bearer SENTINEL-user-token");
        run(identity(Optional.of(SANDBOX), null), client -> {
            for (Map.Entry<String, Map<String, Object>> tool : Map.<String, Map<String, Object>>of(
                    "list_credential_permissions", Map.of(),
                    "request_credential", Map.of("provider", "gitlab", "resource", "acme/shop",
                            "permissions", List.of("push_code"), "reason", "x"),
                    "check_credential_status", Map.of("requestId", UUID.randomUUID().toString()),
                    "list_credentials", Map.of()).entrySet()) {
                McpSchema.CallToolResult result = call(client, tool.getKey(), tool.getValue());
                assertEquals(Boolean.TRUE, result.isError(), tool.getKey());
                assertTrue(text(result).contains(tool.getKey() + " failed unexpectedly"), text(result));
                assertFalse(text(result).contains("SENTINEL"), text(result));
            }
        });
    }

    private interface ClientBody {
        void accept(McpSyncClient client);
    }

    private void run(SandboxIdentityApi identity, ClientBody body) {
        NetworkAccessService network = new NetworkAccessService(new InMemoryRequestRepository(), new SbxCliPolicyAdapter("sbx", true));
        McpContext mcp = McpContext.build(network, identity, credentials);
        Javalin app = Javalin.create(config -> config.jetty.modifyServletContextHandler(handler ->
                handler.addServlet(new ServletHolder(mcp.servlet()), "/mcp/*")));
        JavalinTest.test(app, (server, http) -> {
            try (McpSyncClient client = McpClient
                    .sync(HttpClientStreamableHttpTransport.builder(http.getOrigin() + "/mcp")
                            .httpRequestCustomizer((builder, method, uri, b, ctx) ->
                                    builder.header(McpContext.SANDBOX_NAME_HEADER, "the-placeholder"))
                            .build())
                    .build()) {
                client.initialize();
                body.accept(client);
            }
        });
    }

    private static SandboxIdentityApi identity(Optional<String> resolved, AtomicBoolean registered) {
        return new SandboxIdentityApi() {
            @Override
            public Optional<SandboxRef> resolveSandbox(String identityHeaderValue) {
                return resolved.map(name -> new SandboxRef(name, "id-of-" + name));
            }

            @Override
            public run.fabian.daemon.sandboxidentity.api.SetupReport registerAnyUnregisteredSandboxes() {
                if (registered == null) {
                    throw new AssertionError("should not be called when the identity resolves");
                }
                registered.set(true);
                return new run.fabian.daemon.sandboxidentity.api.SetupReport(0, 0, 0);
            }

            @Override
            public Optional<String> refusalFor(SandboxRef sandbox) {
                return Optional.empty();
            }
        };
    }

    private UUID pollForPending() {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            Optional<UUID> id = credentials.pendingId();
            if (id.isPresent()) {
                return id.get();
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }
        throw new IllegalStateException("no pending credential request appeared within 5s");
    }

    private static McpSchema.CallToolResult call(McpSyncClient client, String tool, Map<String, Object> args) {
        return client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(args).build());
    }

    private static String text(McpSchema.CallToolResult result) {
        return result.content().stream()
                .filter(McpSchema.TextContent.class::isInstance)
                .map(McpSchema.TextContent.class::cast)
                .map(McpSchema.TextContent::text)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no text content in result: " + result));
    }
}
