package run.fabian.daemon.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The installed sbx CLI still has the shape the daemon, the launcher and the kit assume: the sandbox
 * list, the MCP gateway commands of epic 0006 (`mcp add/load/unload/rm`, `secret set/rm`,
 * `inspect --format json`, `create --static-mcp`), policy, kit and `sbx env`. sbx's flags have
 * churned before (`--target` -> `--host`, `--json` -> `--format json`); this is where that shows up first.
 */
@Order(1)
@ExtendWith(E2eSuite.class)
class SbxCliContractTest {

    private final E2eEnvironment env = E2eEnvironment.get();

    @Test
    void lsFormatJsonHasTheFieldsTheDaemonReads() {
        JsonNode rows = env.sbx.lsJson();
        assertTrue(rows.isArray(), "sbx ls --format json must print an array: " + rows);
        JsonNode ours = env.sbx.sandbox(env.a.name).orElseThrow(() -> new AssertionError(env.a + " missing from sbx ls: " + rows));
        for (String field : new String[] {"name", "id", "status"}) {
            assertTrue(ours.hasNonNull(field), "sbx ls row lacks '" + field + "' (SandboxSummary reads it): " + ours);
        }
        String status = ours.path("status").asText();
        assertTrue(status.equals("running") || status.equals("stopped"), "unexpected sbx ls status '" + status + "': " + ours);
    }

    @Test
    void lsReportsASandboxAsRunningWhileACommandRunsInIt() throws Exception {
        // sbx 0.49.1 stops an idle sandbox (nothing attached) after a short while and starts it again
        // on `sbx exec`; goversbx_setup only registers sandboxes `sbx ls` reports as running, and the
        // foreign-attachment check only inspects those - exactly the ones that can be making MCP calls
        // at that moment. Pin that this is what ls says.
        var busy = java.util.concurrent.CompletableFuture.supplyAsync(() -> env.a.sh("sleep 25; echo done"));
        try {
            String status = "";
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(20).toNanos();
            while (!status.equals("running") && System.nanoTime() < deadline) {
                status = env.sbx.sandbox(env.a.name).map(row -> row.path("status").asText()).orElse("<missing>");
                if (!status.equals("running")) {
                    Daemon.sleep(1000);
                }
            }
            assertEquals("running", status, "sbx ls does not report " + env.a + " as running while a command runs in it");
        } finally {
            // The exec may first have to start the stopped sandbox (49 s seen in the nested dev sandbox),
            // so wait as long as Sandbox.sh itself does.
            busy.get(3, java.util.concurrent.TimeUnit.MINUTES);
        }
    }

    /** GitLab credentials (epic 0004) still travel as custom secrets; sandbox identity no longer does. */
    @Test
    void secretSetCustomAcceptsTheFlagsTheDaemonPasses() {
        String help = env.sbx.help("secret", "set-custom").output();
        for (String flag : new String[] {"--sandbox", "--host", "--env", "--placeholder", "--value-stdin", "--no-input"}) {
            assertTrue(help.contains(flag), "sbx secret set-custom --help no longer documents " + flag
                    + " (SbxCliSandboxSecretAdapter passes it)");
        }
    }

    /** Epic 0006: the flags of the gateway commands SbxCliMcpGatewayAdapter and the launcher pass. */
    @Test
    void mcpAndSecretCommandsHaveTheFlagsTheDaemonPasses() {
        assertHelp(new String[] {"mcp", "add"}, "--url", "--skip-ssrf-check", "--header", "--no-input");
        assertHelp(new String[] {"mcp", "load"}, "--sandbox", "--no-input");
        assertHelp(new String[] {"mcp", "unload"}, "--sandbox");
        assertHelp(new String[] {"mcp", "rm"}, "--force", "--no-input");
        assertHelp(new String[] {"mcp", "ls"}, "--quiet");
        assertHelp(new String[] {"secret", "set"}, "--force", "--no-input");
        assertHelp(new String[] {"secret", "rm"}, "--force", "--no-input");
        assertHelp(new String[] {"create"}, "--static-mcp");
        assertHelp(new String[] {"inspect"}, "--format");
    }

    /** P2/P4: the two fields of `sbx inspect --format json` the daemon decides on. */
    @Test
    void inspectJsonReportsTheMcpModeAndTheAttachedServers() {
        JsonNode inspected = env.sbx.inspectJson(env.a.name);
        assertTrue(inspected.isObject(), "sbx inspect --format json must print one object: " + inspected);
        assertEquals("static", inspected.path("mcp_mode").asText(), "'mcp_mode' of a sandbox created with --static-mcp: " + inspected);
        assertTrue(inspected.path("mcp_servers").isArray(), "'mcp_servers' is not a list: " + inspected);
        assertTrue(env.sbx.mcpServers(env.a.name).contains(env.config.anchor),
                "'mcp_servers' does not name the registration given to --static-mcp (" + env.config.anchor + "): " + inspected);
        // E12: `sbx ls` has no MCP fields - the daemon has to inspect each sandbox.
        JsonNode row = env.sbx.sandbox(env.a.name).orElseThrow();
        if (row.has("mcp_mode") || row.has("mcp_servers")) {
            System.out.println("    NOTE: sbx ls --format json now carries MCP fields - the daemon could drop its per-sandbox inspect: " + row);
        }
    }

    /**
     * P1 and P8 as sbx sees them, with the daemon's exact arguments on a registration of this test's
     * own (never loaded into a sandbox): `mcp add` with the header template, `secret set` with the
     * value on stdin (twice: overwriting must not ask), then `mcp rm`, which keeps the header secret
     * and its endpoint record (E13), and the two `secret rm` that remove them.
     */
    @Test
    void aRegistrationWithAHeaderSecretCanBeAddedOverwrittenAndRemovedWithoutATerminal() {
        String registration = E2eConfig.registrationOf(env.config.sandboxPrefix + "-contract");
        String secret = "mcp:" + registration + ":token";
        java.util.List<String> add = java.util.List.of("mcp", "add", registration, "--url", env.config.daemonUrl() + "/mcp",
                "--skip-ssrf-check", "--header", "X-Goversbx-Sandbox-Name: ${token}", "--no-input");
        java.util.List<String> set = java.util.List.of("secret", "set", secret, "--force", "--no-input");
        try {
            Sbx.Result added = env.sbx.run(Sbx.MCP_TIMEOUT, add);
            assertTrue(added.ok(), "sbx mcp add with a header template failed:\n" + added.output());
            assertTrue(env.sbx.mcpRegistrations().contains(registration), "sbx mcp ls --quiet does not list " + registration);

            Sbx.Result first = env.sbx.run(Sbx.MCP_TIMEOUT, set, "gvsbx-e2e-contract-value-1");
            assertTrue(first.ok(), "sbx secret set (value on stdin) failed:\n" + first.output());
            assertFalse(first.output().contains("gvsbx-e2e-contract-value-1"), "sbx secret set echoed the value");
            assertTrue(env.sbx.secretLs().contains(secret), "sbx secret ls does not list " + secret + " after `secret set` said it saved it - "
                    + "the CLI and sandboxd do not share a secret store (XDG_CONFIG_HOME differs?)");
            Sbx.Result second = env.sbx.run(Sbx.MCP_TIMEOUT, set, "gvsbx-e2e-contract-value-2");
            assertTrue(second.ok(), "overwriting the header secret with --force --no-input failed:\n" + second.output());
            // M6: registering again under the same name is accepted.
            assertTrue(env.sbx.run(Sbx.MCP_TIMEOUT, add).ok(), "sbx mcp add on an existing name failed");

            Sbx.Result removed = env.sbx.run(Sbx.MCP_TIMEOUT, java.util.List.of("mcp", "rm", "--force", registration, "--no-input"));
            assertTrue(removed.ok(), "sbx mcp rm --force --no-input failed:\n" + removed.output());
            assertFalse(env.sbx.mcpRegistrations().contains(registration), registration + " is still listed after sbx mcp rm");
            if (!env.sbx.secretLs().contains(secret)) {
                System.out.println("    NOTE: sbx mcp rm removed the header secret too - E13 no longer holds, the daemon's two `secret rm` are redundant");
            }
            // Exactly what the daemon runs (no `-g`: sbx 0.55.0 calls it deprecated, global is the default).
            // sbx prints the removed value masked, but with its first and last characters.
            Sbx.Result secretRemoved = env.sbx.run(Sbx.MCP_TIMEOUT, java.util.List.of("secret", "rm", secret, "--force", "--no-input"));
            assertTrue(secretRemoved.ok(), "sbx secret rm " + secret + " --force --no-input failed:\n" + secretRemoved.output());
            if (secretRemoved.output().contains("deprecated")) {
                System.out.println("    NOTE: sbx says a flag of the daemon's `secret rm` is deprecated: " + secretRemoved.output().lines().filter(line -> line.contains("deprecated")).findFirst().orElse("").strip());
            }
            env.sbx.run(Sbx.MCP_TIMEOUT, java.util.List.of("secret", "rm", secret + ":endpoint", "--force", "--no-input"));
            String left = env.sbx.secretLs();
            assertFalse(left.contains(secret), "the header secret or its endpoint record is still stored after the daemon's cleanup commands:\n" + left);
        } finally {
            env.sbx.mcpRemoveWithSecrets(registration);
        }
    }

    /**
     * P6 rests on this: register-mcp.sh runs as the kit's install and startup hook and points pi,
     * oh-my-pi and agy at `$MCP_GATEWAY_URL`. A probe kit whose two hooks record what they see is
     * layered onto a throwaway sandbox next to the goversbx kit. Measured, not required: the result is
     * printed (and kept in the run directory) either way; only a hook that did not run at all fails.
     */
    @Test
    void whatTheKitsLifecycleHooksSeeOfTheMcpGateway() throws Exception {
        java.nio.file.Path probe = java.nio.file.Files.createDirectories(env.config.runDir.resolve("hookprobe"));
        java.nio.file.Files.writeString(probe.resolve("hookprobe.yaml"), """
                # syntax=docker/sandbox-kit:3
                schemaVersion: "3"
                kind: mixin
                displayName: goversbx e2e hook probe
                description: Records what a kit's lifecycle hooks see of the sandbox's MCP gateway.

                capabilities:
                  - type: com.docker.sandbox/lifecycle@1
                    config:
                      install:
                        - command: sh -c 'echo "install MCP_GATEWAY_URL=${MCP_GATEWAY_URL:-unset} MCP_SENTINEL_TOKEN_NAME=${MCP_SENTINEL_TOKEN_NAME:-unset}" >> /tmp/goversbx-e2e-hook-env'
                          user: agent
                          description: Record the install hook's view of the MCP gateway
                      startup:
                        - command: sh -c 'echo "startup MCP_GATEWAY_URL=${MCP_GATEWAY_URL:-unset} MCP_SENTINEL_TOKEN_NAME=${MCP_SENTINEL_TOKEN_NAME:-unset}" >> /tmp/goversbx-e2e-hook-env'
                          user: agent
                          description: Record the startup hook's view of the MCP gateway
                """);
        String name = env.config.sandboxPrefix + "-hooks";
        Sbx.Result created = env.sbx.run(java.time.Duration.ofMinutes(15), java.util.List.of("create", "--no-progress",
                "--static-mcp", env.config.anchor, "--kit", env.config.kit().toString(), "--kit", probe.toString(), "--name", name, "claude"));
        Sandbox hooks = Sandbox.existing(env.config, env.sbx, name, "claude", env.config.kit(), null);
        try {
            assertTrue(created.ok(), "sbx create with the goversbx kit and a second mixin failed:\n" + created.output());
            String inShell = hooks.sh("echo \"exec MCP_GATEWAY_URL=${MCP_GATEWAY_URL:-unset}\"").lastLine();
            String seen = hooks.readFile("/tmp/goversbx-e2e-hook-env").strip();
            java.nio.file.Files.writeString(env.config.runDir.resolve("hook-env.txt"), inShell + "\n" + seen + "\n");
            System.out.println("    MEASURED (kit lifecycle hooks and the MCP gateway):\n      " + inShell + "\n      " + seen.replace("\n", "\n      "));
            assertTrue(seen.contains("install MCP_GATEWAY_URL="), "the probe kit's install hook did not run:\n" + seen);
            for (String hook : new String[] {"install", "startup"}) {
                boolean ran = seen.contains(hook + " MCP_GATEWAY_URL=");
                boolean sees = seen.lines().anyMatch(line -> line.startsWith(hook + " MCP_GATEWAY_URL=http"));
                System.out.println("    MEASURED: the " + hook + " hook " + (!ran ? "has not run yet" : sees
                        ? "sees MCP_GATEWAY_URL" : "does NOT see MCP_GATEWAY_URL - register-mcp.sh writes no mcp-gateway entry for pi/omp/agy from it"));
            }
        } finally {
            hooks.remove();
        }
    }

    private void assertHelp(String[] command, String... flags) {
        String help = env.sbx.help(command).output();
        for (String flag : flags) {
            assertTrue(help.contains(flag), "sbx " + String.join(" ", command) + " --help no longer documents " + flag);
        }
    }

    @Test
    void policyAllowNetworkIsSandboxScopable() {
        String help = env.sbx.help("policy", "allow", "network").output();
        assertTrue(help.contains("--sandbox"), "sbx policy allow network --help lacks --sandbox (SbxCliPolicyAdapter passes it)");
    }

    @Test
    void lsHasTheFormatFlag() {
        assertTrue(env.sbx.help("ls").output().contains("--format"),
                "sbx ls --help lacks --format (the daemon's default GOVERSBX_SBX_LS_FORMAT_ARGS is '--format json')");
    }

    @Test
    void theKitValidates() {
        // A v3 source kit: validating it builds it with sbx's kit builder (sbx >= 0.51).
        Sbx.Result result = env.sbx.kitValidate(env.config.kit());
        assertTrue(result.ok(), "sbx kit validate " + env.config.kit() + " failed:\n" + result.output());
    }

    /** Spec 0003 slice 3, S25: what scripts/goversbx relies on in `sbx env`. */
    @Test
    void envPlanPrintsTheSandboxNameAndTheEnvVerbsTakeTheLaunchersFlags() throws Exception {
        java.nio.file.Path project = java.nio.file.Files.createDirectories(env.config.runDir.resolve("plan-probe"));
        java.nio.file.Files.writeString(project.resolve("sbxenv.yaml"), "schemaVersion: \"1\"\nagent: shell\nworkspace: .\n");

        // A path argument, so the machine's ~/.sbxenv.yaml plays no part in this check.
        Sbx.Result plan = env.sbx.run("env", "plan", "--name", "goversbx-plan-probe", project.toString());
        assertTrue(plan.ok(), "sbx env plan failed:\n" + plan.output());
        assertTrue(plan.stdout().lines().anyMatch(line -> line.matches(" *Name: +goversbx-plan-probe *")),
                "sbx env plan no longer prints 'Name:   <sandbox>' on stdout - scripts/goversbx reads the name there:\n" + plan.output());

        for (String verb : new String[] {"create", "run"}) {
            String help = env.sbx.help("env", verb).output();
            assertTrue(help.contains("--name") && help.contains("--force"), "sbx env " + verb + " --help lacks --name or --force");
        }
        assertTrue(env.sbx.help("env", "plan").output().contains("--name"), "sbx env plan --help lacks --name");
    }

    /** Spec 0003 slice 4, S14: what `goversbx upgrade` reads and calls. */
    @Test
    void inspectJsonNamesKitsAndCreatingVersionAndKitAddTakesKitArgs() throws Exception {
        Sbx.Result inspect = env.sbx.run("inspect", env.a.name, "--format", "json");
        assertTrue(inspect.ok(), "sbx inspect --format json failed:\n" + inspect.output());
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(inspect.stdout());
        assertTrue(json.path("kits").isArray() && json.path("kits").size() >= 2, "inspect JSON has no 'kits' list with the workload and our kit:\n" + inspect.stdout());
        boolean ours = false;
        for (var kit : json.path("kits")) {
            ours |= kit.asText().equals(env.config.kit().toString());
        }
        assertTrue(ours, "inspect JSON does not list the goversbx kit by its directory path - `goversbx upgrade` could not tell it is there:\n" + inspect.stdout());
        assertTrue(json.path("created_version").asText().startsWith("v"), "inspect JSON has no 'created_version':\n" + inspect.stdout());
        assertTrue(json.has("sessions") && json.has("state"), "inspect JSON lacks 'sessions' or 'state'");

        boolean listed = false;
        for (var row : env.sbx.lsJson()) {
            if (row.path("name").asText().equals(env.a.name)) {
                for (var workspace : row.path("workspaces")) {
                    listed |= env.config.workspace != null && workspace.asText().equals(env.config.workspace.toString());
                }
            }
        }
        assertTrue(listed || env.config.workspace == null, "sbx ls --format json does not list the workspace of " + env.a.name + " under 'workspaces'");
        assertTrue(env.sbx.help("kit", "add").output().contains("--kit-arg"), "sbx kit add --help lacks --kit-arg");
    }
}
