package run.fabian.daemon.sandboxidentity.api;

import java.util.Objects;

/**
 * One sandbox incarnation an identity token was registered for: its {@code name} and the {@code id}
 * {@code sbx ls} reported for it. The id changes when a sandbox is removed and created again under
 * the same name; it is null when unknown (a token registered before ids were recorded, or through
 * the admin endpoint for a sandbox {@code sbx ls} did not list).
 */
public record SandboxRef(String name, String id) {

    public SandboxRef {
        Objects.requireNonNull(name, "name");
    }
}
