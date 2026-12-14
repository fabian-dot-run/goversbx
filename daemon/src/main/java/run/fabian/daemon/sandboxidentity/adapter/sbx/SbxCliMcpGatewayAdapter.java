package run.fabian.daemon.sandboxidentity.adapter.sbx;

import run.fabian.daemon.sandboxidentity.application.port.SbxMcpGatewayPort;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * {@link SbxMcpGatewayPort} on the sbx CLI (needs sbx 0.55). The token goes to {@code sbx secret set}
 * on stdin, never as an argument - argv is visible to every process of the host user. Every call
 * carries {@code --no-input}; {@code rm} and an overwriting {@code secret set} ask for confirmation
 * otherwise and fail without a terminal.
 */
public final class SbxCliMcpGatewayAdapter implements SbxMcpGatewayPort {

    private static final Logger log = LoggerFactory.getLogger(SbxCliMcpGatewayAdapter.class);
    /** The header the gateway sends; its value is the registration's secret named {@code token}. */
    private static final String HEADER_TEMPLATE = "X-Goversbx-Sandbox-Name: ${token}";
    /** Longer than any of these commands takes (a load into a stopped sandbox starts it), short enough to notice a hang. */
    private static final java.time.Duration TIMEOUT = java.time.Duration.ofSeconds(120);

    private final String sbxBinary;
    private final boolean dryRun;
    private final String endpointUrl;
    private final ObjectMapper mapper = new ObjectMapper();

    /** @param endpointUrl the daemon's MCP endpoint as the gateway on the host reaches it */
    public SbxCliMcpGatewayAdapter(String sbxBinary, boolean dryRun, String endpointUrl) {
        this.sbxBinary = sbxBinary;
        this.dryRun = dryRun;
        this.endpointUrl = endpointUrl;
    }

    @Override
    public Result attach(String sandboxName, String token) {
        String registration = SbxMcpGatewayPort.registrationName(sandboxName);
        List<String> add = List.of(sbxBinary, "mcp", "add", registration, "--url", endpointUrl,
                "--skip-ssrf-check", "--header", HEADER_TEMPLATE, "--no-input");
        List<String> secret = List.of(sbxBinary, "secret", "set", secretName(registration), "--force", "--no-input");
        List<String> load = List.of(sbxBinary, "mcp", "load", registration, "--sandbox", sandboxName, "--no-input");

        if (dryRun) {
            // Nothing runs, so the value has no other way out: the dry-run output is the only place
            // an operator can read which token would have been set.
            String fakeOutput = "dry-run: would execute: " + String.join(" ", add) + "; "
                    + String.join(" ", secret) + " <stdin:" + token + ">; " + String.join(" ", load);
            log.info(fakeOutput);
            return new Result(true, fakeOutput);
        }

        StringBuilder output = new StringBuilder();
        for (Step step : List.of(new Step("mcp add", add, null), new Step("secret set", secret, token),
                new Step("mcp load", load, null))) {
            Run run = run(step.command(), step.stdin());
            output.append(run.output()).append('\n');
            if (run.exitCode() != 0) {
                log.warn("sbx {} failed (exit {}) for sandbox={}: {}", step.name(), run.exitCode(), sandboxName, run.output());
                return new Result(false, "sbx " + step.name() + " failed: " + run.output());
            }
        }
        log.info("Gateway registration {} attached to sandbox={}", registration, sandboxName);
        return new Result(true, output.toString().trim());
    }

    @Override
    public Optional<McpState> inspect(String sandboxName) {
        if (dryRun) {
            return Optional.of(new McpState("static", List.of()));
        }
        Run run = run(List.of(sbxBinary, "inspect", sandboxName, "--format", "json", "--no-input"), null);
        if (run.exitCode() != 0) {
            log.warn("sbx inspect failed (exit {}) for sandbox={}: {}", run.exitCode(), sandboxName, run.output());
            return Optional.empty();
        }
        try {
            return Optional.of(parse(run.output(), mapper));
        } catch (Exception e) {
            log.warn("sbx inspect answered something unreadable for sandbox={}: {}", sandboxName, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void remove(String sandboxName) {
        String registration = SbxMcpGatewayPort.registrationName(sandboxName);
        List<List<String>> commands = List.of(
                List.of(sbxBinary, "mcp", "rm", "--force", registration, "--no-input"),
                // `sbx mcp rm` keeps the header secret and its endpoint record (epic 0006 E13).
                List.of(sbxBinary, "secret", "rm", secretName(registration), "--force", "--no-input"),
                List.of(sbxBinary, "secret", "rm", secretName(registration) + ":endpoint", "--force", "--no-input"));
        for (List<String> command : commands) {
            if (dryRun) {
                log.info("dry-run: would execute: {}", String.join(" ", command));
                continue;
            }
            Run run = run(command, null);
            if (run.exitCode() != 0) {
                // Removing the secret can take its endpoint record with it: a miss here is expected.
                // sbx's words are not logged: `secret rm` shows the value's first and last characters.
                log.info("sbx {} answered exit {}", String.join(" ", command.subList(1, 3)), run.exitCode());
            }
        }
        log.info("Gateway registration {} removed", registration);
    }

    static McpState parse(String json, ObjectMapper mapper) throws Exception {
        Inspected inspected = mapper.readValue(json, Inspected.class);
        if (inspected.mode() == null) {
            throw new IllegalArgumentException("no mcp_mode");
        }
        return new McpState(inspected.mode(), inspected.servers() == null ? List.of() : inspected.servers());
    }

    private static String secretName(String registration) {
        return "mcp:" + registration + ":token";
    }

    /**
     * Runs one sbx command; a start failure is exit -1 with the reason as output, a command that does
     * not finish within {@link #TIMEOUT} is killed and is exit -2. Never throws. The output goes to
     * a file, not a pipe: a process sbx starts on the side (sandboxd) can inherit a pipe and keep
     * it open long after sbx has exited.
     */
    private Run run(List<String> command, String stdinValue) {
        java.nio.file.Path out = null;
        try {
            out = java.nio.file.Files.createTempFile("goversbx-sbx", ".out");
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            try (OutputStream stdin = process.getOutputStream()) {
                if (stdinValue != null) {
                    stdin.write(stdinValue.getBytes(StandardCharsets.UTF_8));
                }
            } catch (java.io.IOException e) {
                // sbx exited (or closed stdin) before reading the value; its exit code tells.
            }
            if (!process.waitFor(TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Run(-2, "no answer within " + TIMEOUT.toSeconds() + "s - stopped. "
                        + java.nio.file.Files.readString(out).trim());
            }
            return new Run(process.exitValue(), java.nio.file.Files.readString(out).trim());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Run(-1, "interrupted");
        } catch (Exception e) {
            List<String> shown = new ArrayList<>(command.subList(1, Math.min(command.size(), 3)));
            log.error("Failed to invoke sbx {}", String.join(" ", shown), e);
            return new Run(-1, "exception: " + e.getMessage());
        } finally {
            if (out != null) {
                try {
                    java.nio.file.Files.deleteIfExists(out);
                } catch (java.io.IOException ignored) {
                    // a leftover temp file holds sbx's words only, never the token
                }
            }
        }
    }

    private record Step(String name, List<String> command, String stdin) {
    }

    private record Run(int exitCode, String output) {
    }

    /** The two fields of {@code sbx inspect --format json} this needs (one object per sandbox). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Inspected(@JsonProperty("mcp_mode") String mode, @JsonProperty("mcp_servers") List<String> servers) {
    }
}
