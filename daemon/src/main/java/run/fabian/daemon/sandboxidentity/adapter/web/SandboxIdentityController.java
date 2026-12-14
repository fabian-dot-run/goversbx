package run.fabian.daemon.sandboxidentity.adapter.web;

import run.fabian.daemon.sandboxidentity.application.SandboxIdentityService;
import io.javalin.router.JavalinDefaultRoutingApi;

import java.util.Map;

/**
 * Operator-facing: registers a sandbox with the sbx MCP gateway (the launcher calls this right after
 * {@code sbx env create}) and lists what the human has to fix before a sandbox is served. Loopback-only, like {@code AdminApiController} - this mints trust, so it
 * must never be reachable from inside a sandbox.
 */
public final class SandboxIdentityController {

    private final SandboxIdentityService service;

    public SandboxIdentityController(SandboxIdentityService service) {
        this.service = service;
    }

    public void registerRoutes(JavalinDefaultRoutingApi routes) {
        routes.post("/api/sandboxes/{name}/register", ctx -> {
            String name = ctx.pathParam("name");
            if (name == null || name.isBlank()) {
                ctx.status(400).json(Map.of("error", "sandbox name is required"));
                return;
            }
            ctx.json(service.register(name));
        });
        routes.get("/api/sandboxes/problems", ctx -> ctx.json(service.problems()));
    }
}
