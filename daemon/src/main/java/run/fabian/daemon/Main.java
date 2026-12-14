package run.fabian.daemon;

import run.fabian.daemon.admin.AdminEventStream;
import run.fabian.daemon.admin.AdminTokenFilter;
import run.fabian.daemon.admin.BrowserOpener;
import run.fabian.daemon.admin.DaemonConfig;
import run.fabian.daemon.admin.DashboardAutoOpener;
import run.fabian.daemon.credentialaccess.adapter.gitlab.HttpGitLabProvider;
import run.fabian.daemon.credentialaccess.adapter.network.NetworkAccessHostAdapter;
import run.fabian.daemon.credentialaccess.adapter.persistence.FileCredentialStore;
import run.fabian.daemon.credentialaccess.adapter.sbx.SbxCliSandboxSecretAdapter;
import run.fabian.daemon.credentialaccess.adapter.web.CredentialAdminController;
import run.fabian.daemon.credentialaccess.application.CredentialAccessService;
import run.fabian.daemon.mcp.McpContext;
import run.fabian.daemon.networkaccess.adapter.persistence.InMemoryRequestRepository;
import run.fabian.daemon.networkaccess.adapter.sbx.SbxCliPolicyAdapter;
import run.fabian.daemon.networkaccess.adapter.web.AdminApiController;
import run.fabian.daemon.networkaccess.adapter.web.JsonSupport;
import run.fabian.daemon.networkaccess.application.NetworkAccessService;
import run.fabian.daemon.networkaccess.application.port.RequestRepository;
import run.fabian.daemon.networkaccess.application.port.SbxPolicyPort;
import run.fabian.daemon.sandboxidentity.adapter.persistence.FileSandboxRegistrationStore;
import run.fabian.daemon.sandboxidentity.adapter.sbx.SbxCliMcpGatewayAdapter;
import run.fabian.daemon.sandboxidentity.adapter.sbx.SbxCliSandboxListAdapter;
import run.fabian.daemon.sandboxidentity.adapter.web.SandboxIdentityController;
import run.fabian.daemon.sandboxidentity.application.SandboxIdentityService;
import run.fabian.daemon.sandboxidentity.application.port.SbxMcpGatewayPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort;
import run.fabian.daemon.sbxjson.SbxJsonCommand;
import run.fabian.daemon.userdefaults.ConfigCommand;
import io.javalin.Javalin;
import io.javalin.json.JavalinJackson;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) {
        // What the daemon says is read by agents and matched by scripts: always English, whatever the
        // host's language is (json-schema-validator would answer a German host in German).
        Locale.setDefault(Locale.ENGLISH);
        // `goversbx-daemon config ...` is the file work behind `goversbx setup/init/run`: no daemon.
        if (args.length > 0 && args[0].equals("config")) {
            System.exit(new ConfigCommand(System.out, System.err).run(List.of(args).subList(1, args.length)));
        }
        // `goversbx-daemon sbx-json ...` reads sbx's JSON on stdin for the launcher: no daemon either.
        if (args.length > 0 && args[0].equals("sbx-json")) {
            System.exit(new SbxJsonCommand(System.in, System.out, System.err).run(List.of(args).subList(1, args.length)));
        }
        int sandboxApiPort = intEnv("GOVERSBX_SANDBOX_API_PORT", 8787);
        int adminPort = intEnv("GOVERSBX_ADMIN_PORT", 8788);
        // Only the sbx MCP gateway on the host calls this listener (epic 0006); no sandbox does.
        String sandboxApiBind = env("GOVERSBX_SANDBOX_API_BIND", "127.0.0.1");
        String sbxBinary = env("GOVERSBX_SBX_BINARY", "sbx");
        boolean dryRun = Boolean.parseBoolean(env("GOVERSBX_SBX_DRY_RUN", "true"));
        Pattern identitySandboxPattern = Pattern.compile(env("GOVERSBX_IDENTITY_SANDBOX_PATTERN", ".*"));
        List<String> lsFormatArgs = List.of(env("GOVERSBX_SBX_LS_FORMAT_ARGS", "--format json").split(" "));
        int identityCleanupSeconds = intEnv("GOVERSBX_IDENTITY_CLEANUP_SECONDS", 60);

        RequestRepository repository = new InMemoryRequestRepository();
        SbxPolicyPort sbxPolicyPort = new SbxCliPolicyAdapter(sbxBinary, dryRun);
        // The admin port is passed in so the request flow itself refuses a host that points at the
        // daemon's own admin API (threat-model F3).
        NetworkAccessService networkAccessService = new NetworkAccessService(repository, sbxPolicyPort, adminPort);

        // The gateway calls from the host, so it reaches the daemon on loopback whatever the bind is.
        SbxMcpGatewayPort sbxMcpGatewayPort = new SbxCliMcpGatewayAdapter(
                sbxBinary, dryRun, "http://127.0.0.1:" + sandboxApiPort + "/mcp");
        SbxSandboxListPort sbxSandboxListPort = new SbxCliSandboxListAdapter(sbxBinary, lsFormatArgs);
        DaemonConfig config = DaemonConfig.load();

        // Registrations outlive the daemon: what they describe lives in sbx, so a restart must not
        // forget them (a sandbox would otherwise get "please retry" on its first call after one).
        FileSandboxRegistrationStore registrationStore =
                new FileSandboxRegistrationStore(DaemonConfig.sandboxRegistrationsFile());
        SandboxIdentityService sandboxIdentityService = new SandboxIdentityService(
                sbxMcpGatewayPort, sbxSandboxListPort, registrationStore, identitySandboxPattern);
        log.info("Sandbox registrations are kept in {}", registrationStore.file());

        // Credentials (epic 0004): GitLab tokens minted with the user's own token, attached to one
        // sandbox behind a placeholder. Refused in dry-run - a real token must not be minted for a
        // sandbox it can never reach.
        String gitLabUrlOverride = env("GOVERSBX_GITLAB_URL", null);
        // glab, the token command and sbx run in the state dir, never in the directory the daemon was
        // started from (a project a sandbox can write to: glab would read its repo-local config).
        Path workingDirectory = DaemonConfig.workingDirectory();
        HttpGitLabProvider gitLab = new HttpGitLabProvider(
                env("GOVERSBX_GLAB", "glab"), DaemonConfig.gitLabSettingsFile(), gitLabUrlOverride, workingDirectory,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(), Clock.systemUTC());
        FileCredentialStore credentialStore = new FileCredentialStore(DaemonConfig.credentialsFile());
        CredentialAccessService credentialAccessService = new CredentialAccessService(
                List.of(gitLab), new SbxCliSandboxSecretAdapter(sbxBinary, workingDirectory), credentialStore,
                new NetworkAccessHostAdapter(networkAccessService), Clock.systemUTC(), dryRun);
        credentialAccessService.start();
        log.info("Sandbox credentials are kept in {}", credentialStore.file());

        McpContext mcp = McpContext.build(networkAccessService, sandboxIdentityService, credentialAccessService);

        // Javalin 7: routes are registered on config.routes inside create(...), not on the instance.
        Javalin sandboxApp = Javalin.create(cfg -> {
            cfg.jetty.modifyServletContextHandler(handler ->
            {
                handler.addServlet(new ServletHolder(mcp.servlet()), "/mcp/*");
                handler.addServlet(new ServletHolder(mcp.setupServlet()), McpContext.SETUP_ENDPOINT + "/*");
            });
            cfg.routes.get("/api/health", ctx -> ctx.json(Map.of("status", "ok")));
        });
        sandboxApp.start(sandboxApiBind, sandboxApiPort);
        log.info("MCP endpoint for the sbx gateway listening on {}:{}/mcp", sandboxApiBind, sandboxApiPort);

        // Registrations of sandboxes that are gone are removed from sbx: at startup, then on a timer.
        ScheduledExecutorService identityCleanup = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "identity-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        identityCleanup.scheduleWithFixedDelay(sandboxIdentityService::removeRegistrationsOfRemovedSandboxes,
                0, identityCleanupSeconds, TimeUnit.SECONDS);

        AdminEventStream eventStream = new AdminEventStream(networkAccessService, credentialAccessService);
        Javalin adminApp = Javalin.create(cfg -> {
            cfg.jsonMapper(new JavalinJackson(JsonSupport.MAPPER, false));
            cfg.staticFiles.add("/public");
            // Token gate first, so it runs before any admin API/SSE handler (static files + /api/health
            // stay public). The loopback bind is not a boundary against a sandbox - see threat-model F3.
            AdminTokenFilter.register(cfg.routes, config.adminToken());
            new AdminApiController(networkAccessService).registerRoutes(cfg.routes);
            eventStream.registerRoutes(cfg.routes);
            new SandboxIdentityController(sandboxIdentityService).registerRoutes(cfg.routes);
            new CredentialAdminController(credentialAccessService).registerRoutes(cfg.routes);
        });
        adminApp.start("127.0.0.1", adminPort);
        log.info("Admin UI + API listening on 127.0.0.1:{} (loopback only, token-gated)", adminPort);

        if (config.autoOpenDashboard()) {
            DashboardAutoOpener autoOpener = new DashboardAutoOpener(
                    adminPort, config.adminToken(), new BrowserOpener(config.browserOpenerCommand()),
                    eventStream::hasConnectedClients, config.autoOpenCooldownMillis());
            networkAccessService.subscribe(autoOpener);
            credentialAccessService.subscribe(autoOpener);
            log.info("Dashboard auto-open is on (disable via autoOpenDashboard=false in the config file)");
        }

        if (dryRun) {
            log.warn("GOVERSBX_SBX_DRY_RUN=true - approvals and sandbox-identity registration will NOT actually call the sbx CLI; credential requests are refused");
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            identityCleanup.shutdownNow();
            credentialAccessService.stop();
            mcp.close();
            sandboxApp.stop();
            adminApp.stop();
        }));
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static int intEnv(String name, int defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : Integer.parseInt(value);
    }
}
