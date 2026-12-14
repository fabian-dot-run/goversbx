package run.fabian.daemon.sandboxidentity.adapter.sbx;

import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort;
import run.fabian.daemon.sandboxidentity.application.port.SbxSandboxListPort.RunningSandbox;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Read-only - no dry-run mode needed, unlike the mutating {@code sbx} adapters in this package.
 * {@code sbx ls}'s JSON flag spelling changed across versions ({@code --json} pre-0.48.0,
 * {@code --format json} from 0.48.0 on); {@code lsFormatArgs} is configurable
 * (`GOVERSBX_SBX_LS_FORMAT_ARGS`) rather than hardcoded for exactly that reason.
 */
public final class SbxCliSandboxListAdapter implements SbxSandboxListPort {

    private static final Logger log = LoggerFactory.getLogger(SbxCliSandboxListAdapter.class);

    private final String sbxBinary;
    private final List<String> lsFormatArgs;
    private final ObjectMapper mapper = new ObjectMapper();

    public SbxCliSandboxListAdapter(String sbxBinary, List<String> lsFormatArgs) {
        this.sbxBinary = sbxBinary;
        this.lsFormatArgs = lsFormatArgs;
    }

    @Override
    public List<RunningSandbox> listRunningSandboxes() {
        List<RunningSandbox> running = running(listAll().orElse(new SandboxSummary[0]));
        log.info("sbx ls: running sandboxes {}", running.stream().map(RunningSandbox::name).toList());
        return running;
    }

    /** Stopped sandboxes count too: one is registered right after {@code sbx env create}. */
    @Override
    public Optional<String> idOf(String name) {
        return Arrays.stream(listAll().orElse(new SandboxSummary[0]))
                .filter(s -> name.equals(s.name()) && s.id() != null)
                .map(SandboxSummary::id)
                .findFirst();
    }

    @Override
    public Optional<List<RunningSandbox>> listAllSandboxes() {
        return listAll().map(all -> Arrays.stream(all).map(s -> new RunningSandbox(s.name(), s.id())).toList());
    }

    /** Every sandbox {@code sbx ls} lists, in any state; empty when it fails. */
    private Optional<SandboxSummary[]> listAll() {
        List<String> command = new java.util.ArrayList<>();
        command.add(sbxBinary);
        command.add("ls");
        command.addAll(lsFormatArgs);
        command.add("--no-input"); // never wait on a prompt (e.g. Docker sign-in)

        try {
            Process process = new ProcessBuilder(command).start();
            String output;
            try (BufferedReader reader =
                    new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                output = reader.lines().collect(Collectors.joining("\n"));
            }
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                log.warn("sbx ls failed (exit {}): {}", exitCode, output);
                return Optional.empty();
            }
            return Optional.of(parse(output, mapper));
        } catch (Exception e) {
            log.error("Failed to invoke sbx ls", e);
            return Optional.empty();
        }
    }

    static List<RunningSandbox> parseRunningSandboxes(String json, ObjectMapper mapper) throws Exception {
        return running(parse(json, mapper));
    }

    private static SandboxSummary[] parse(String json, ObjectMapper mapper) throws Exception {
        return mapper.readValue(json, SandboxSummary[].class);
    }

    private static List<RunningSandbox> running(SandboxSummary[] sandboxes) {
        return Arrays.stream(sandboxes)
                .filter(s -> "running".equals(s.status()))
                .map(s -> new RunningSandbox(s.name(), s.id()))
                .toList();
    }
}
