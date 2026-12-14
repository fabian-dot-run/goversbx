package run.fabian.daemon.e2e;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * The one shared fixture of the suite: the real sbx, one daemon (restartable, keeps its state dir),
 * the anchor registration pointing at that daemon's setup endpoint, and two throwaway sandboxes in
 * static MCP mode created with the anchor and the goversbx kit - {@code <prefix>-a} with a
 * workspace, {@code <prefix>-b} without, so that both exist before the daemon's first registration
 * (the only situation that can reveal two sandboxes' identities colliding). Built on first use,
 * torn down once when the test run ends ({@link E2eSuite}): sandboxes, then every registration and
 * secret the run left in sbx.
 */
final class E2eEnvironment implements AutoCloseable {

    private static E2eEnvironment instance;
    private static Throwable setupFailure;

    final E2eConfig config;
    final Sbx sbx;
    final Path daemonLog;
    final Path daemonState;
    final Sandbox a;
    final Sandbox b;
    private Daemon daemon;
    private final List<Sandbox> created = new ArrayList<>();
    /** False when the machine already had a registration named like the anchor and the run uses its own. */
    private boolean anchorRegistered;

    static synchronized E2eEnvironment get() {
        if (setupFailure != null) {
            throw new IllegalStateException("e2e environment setup failed earlier: " + setupFailure.getMessage(), setupFailure);
        }
        if (instance == null) {
            try {
                instance = new E2eEnvironment();
            } catch (Throwable t) {
                setupFailure = t;
                throw t;
            }
        }
        return instance;
    }

    private E2eEnvironment() {
        config = E2eConfig.load();
        System.out.println("== goversbx e2e: " + config);
        sbx = new Sbx(config.sbxBinary);
        String version = sbx.version();
        if (version.isBlank()) {
            fail("sbx version printed nothing");
        }
        // Fails fast, with sbx's own message, if nobody is signed in or the daemon is unavailable.
        List<String> leftovers = new ArrayList<>();
        sbx.lsJson().forEach(row -> {
            String name = row.path("name").asText();
            if (name.startsWith("goversbx-e2e-")) {
                leftovers.add(name);
            }
        });
        if (!leftovers.isEmpty()) {
            System.out.println("    WARNING: sandboxes left over from an earlier run (not touched): " + leftovers
                    + " - remove with: sbx rm --force " + String.join(" ", leftovers));
        }
        daemonLog = config.runDir.resolve("daemon.log");
        daemonState = config.runDir.resolve("state");
        daemon = Daemon.start(config, daemonState, daemonLog);
        System.out.println("== daemon up: the sbx MCP gateway reaches it at " + config.daemonUrl()
                + ", admin at " + daemon.admin("/") + " (registration limited to " + config.identityPattern() + ")");
        try {
            daemon.assertGatewayCanOpenItsListeningStream();
            registerAnchor();
            a = createSandbox(config.sandboxPrefix + "-a", "claude", config.kit(), config.workspace);
            b = createSandbox(config.sandboxPrefix + "-b", "claude", config.kit(), null);
        } catch (Throwable t) {
            // Nobody closes a fixture whose constructor threw: leave nothing behind in sbx.
            close();
            throw t;
        }
        System.out.println("== sandboxes ready: " + a + (a.workspace == null ? " (no workspace)" : " (workspace " + a.workspace + ")")
                + ", " + b + " (no workspace). If this JVM dies, remove them with: sbx rm --force " + a + " " + b
                + " and the registrations with: sbx mcp rm --force " + config.anchor + " (plus any goversbx-" + config.sandboxPrefix + "-*)");
    }

    /**
     * The anchor (epic 0006, P3): one shared registration pointing at the daemon's setup endpoint.
     * A sandbox created with it is static and can call goversbx_setup. sbx connects to the URL while
     * registering, so this runs after the daemon is up. A registration named `goversbx` that exists
     * already is the user's own (a host where `goversbx setup` ran, pointing at their daemon): it is
     * not overwritten; the run registers an anchor under its own name instead.
     */
    private void registerAnchor() {
        if (sbx.mcpRegistrations().contains(E2eConfig.ANCHOR)) {
            config.anchor = config.sandboxPrefix + "-anchor";
            System.out.println("    NOTE: a registration '" + E2eConfig.ANCHOR + "' exists already and is left alone; "
                    + "this run's anchor is '" + config.anchor + "'");
        }
        Sbx.Result added = sbx.mcpAddUrl(config.anchor, config.setupEndpoint());
        if (!added.ok()) {
            fail("sbx mcp add " + config.anchor + " --url " + config.setupEndpoint() + " failed:\n" + added.output());
        }
        anchorRegistered = true;
    }

    /** A static sandbox with the anchor and the kit; removed with the others at teardown. */
    Sandbox createSandbox(String name, String agent, Path kit, Path workspace) {
        Sandbox sandbox = Sandbox.create(config, sbx, name, agent, kit, workspace);
        created.add(sandbox);
        return sandbox;
    }

    /** A sandbox in dynamic MCP mode (no anchor, no kit, no workspace); removed with the others at teardown. */
    Sandbox createDynamicSandbox(String name, String agent) {
        Sandbox sandbox = Sandbox.createDynamic(config, sbx, name, agent);
        created.add(sandbox);
        return sandbox;
    }

    /** Removes a sandbox this fixture created before the run ends. */
    void remove(Sandbox sandbox) {
        sandbox.remove();
        created.remove(sandbox);
    }

    Daemon daemon() {
        return daemon;
    }

    /** Decides a request as denied through the admin API (used to tidy up check requests). */
    void deny(String requestId) {
        daemon.deny(requestId);
    }

    /** SIGTERM + start again with the same state dir, the way `goversbx stop && goversbx start` does. */
    Daemon restartDaemon() {
        daemon.stop();
        daemon = Daemon.start(config, daemonState, daemonLog);
        return daemon;
    }

    /** Stops the daemon, drops its saved registrations (as if the file were lost), starts it again. */
    Daemon restartDaemonWithoutSavedRegistrations() {
        daemon.stop();
        try {
            Files.deleteIfExists(daemonState.resolve("sandbox-registrations.json"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        daemon = Daemon.start(config, daemonState, daemonLog);
        return daemon;
    }

    @Override
    public void close() {
        System.out.println("== e2e teardown");
        if (daemon != null) {
            daemon.stop();
            System.out.println("    daemon stopped; log kept at " + daemonLog);
        }
        if (config.keep) {
            System.out.println("    GOVERSBX_E2E_KEEP set - keeping " + created + "; remove with: sbx rm --force "
                    + String.join(" ", created.stream().map(Sandbox::toString).toList()));
            return;
        }
        for (Sandbox sandbox : created) {
            sandbox.remove();
        }
        removeStraySandboxes();
        removeRegistrations();
    }

    /**
     * Sandboxes under this run's prefix that are still listed: one whose `sbx create` was killed on a
     * timeout, or one a test created itself and could not remove.
     */
    private void removeStraySandboxes() {
        try {
            for (var row : sbx.lsJson()) {
                String name = row.path("name").asText();
                if (name.startsWith(config.sandboxPrefix + "-")) {
                    System.out.println("    removing a sandbox of this run that was left behind: " + name);
                    sbx.rmForce(name);
                }
            }
        } catch (RuntimeException e) {
            System.out.println("    WARNING: could not look for sandboxes left behind (" + e.getMessage() + ") - check `sbx ls`");
        }
    }

    /**
     * The daemon is stopped, so nothing cleans up after the sandboxes just removed (P8): every
     * registration `goversbx-<prefix>...` goes here, with its header secret and endpoint record
     * (`sbx mcp rm` keeps both, E13), and the anchor if this run registered it.
     */
    private void removeRegistrations() {
        String ours = E2eConfig.registrationOf(config.sandboxPrefix);
        try {
            for (String registration : sbx.mcpRegistrations()) {
                if (registration.startsWith(ours)) {
                    sbx.mcpRemoveWithSecrets(registration);
                }
            }
            if (anchorRegistered) {
                sbx.run("mcp", "rm", "--force", config.anchor, "--no-input");
            }
            String secrets = sbx.secretLs();
            if (secrets.contains("mcp:" + ours)) {
                System.out.println("    WARNING: secrets of this run are left in sbx - remove them by hand (sbx secret rm <name> -f)");
            }
        } catch (RuntimeException e) {
            System.out.println("    WARNING: could not clean up the run's MCP registrations (" + e.getMessage()
                    + ") - check `sbx mcp ls` and `sbx secret ls`");
        }
    }
}
