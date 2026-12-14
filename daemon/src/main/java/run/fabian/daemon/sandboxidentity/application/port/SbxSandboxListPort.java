package run.fabian.daemon.sandboxidentity.application.port;

import java.util.List;
import java.util.Optional;

/** Driven port for discovering sandboxes via {@code sbx ls}. */
public interface SbxSandboxListPort {

    List<RunningSandbox> listRunningSandboxes();

    /**
     * The id of the sandbox named {@code name}, when {@code sbx ls} lists one - for a registration
     * by name only (the admin endpoint). An adapter that sees stopped sandboxes too should include
     * them: a sandbox is registered right after {@code sbx env create}, possibly before it runs.
     */
    default Optional<String> idOf(String name) {
        return listRunningSandboxes().stream()
                .filter(sandbox -> sandbox.name().equals(name) && sandbox.id() != null)
                .map(RunningSandbox::id)
                .findFirst();
    }

    /**
     * Every sandbox {@code sbx ls} lists, in any state - or empty when {@code sbx ls} failed, which
     * must not be read as "no sandbox exists" (the cleanup of removed sandboxes depends on it).
     */
    default Optional<List<RunningSandbox>> listAllSandboxes() {
        return Optional.of(listRunningSandboxes());
    }

    /**
     * One running sandbox. {@code id} changes when a sandbox is removed and created again under the
     * same name - which also drops its sandbox-scoped secrets - so it is what tells two
     * incarnations of a name apart. May be {@code null} if {@code sbx ls} doesn't report one.
     */
    record RunningSandbox(String name, String id) {
    }
}
