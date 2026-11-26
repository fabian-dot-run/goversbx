package run.fabian.daemon.credentialaccess.adapter.web;

import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.credentialaccess.application.CredentialAccessService;
import run.fabian.daemon.credentialaccess.application.port.CredentialProvider;
import run.fabian.daemon.credentialaccess.application.port.CredentialStore;
import run.fabian.daemon.credentialaccess.application.port.ProviderException;
import run.fabian.daemon.credentialaccess.application.port.ProviderStatus;
import run.fabian.daemon.credentialaccess.application.port.SandboxSecretPort;
import run.fabian.daemon.credentialaccess.domain.MintedToken;
import run.fabian.daemon.credentialaccess.domain.Permission;
import run.fabian.daemon.credentialaccess.domain.PermissionCatalog;
import run.fabian.daemon.credentialaccess.domain.ResourceKind;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A real {@link CredentialAccessService} (real mode) on hand-written fakes: a GitLab provider with a
 * three-permission catalog, an in-memory secret port and store. Shared by the admin web tests.
 */
public final class CredentialServiceFixture {

    /** The token command the fake provider accepts in {@code configure}. */
    public static final String WORKING_COMMAND = "print-token";

    public final FakeProvider provider = new FakeProvider();
    public final List<String> attached = new ArrayList<>();
    public final CredentialAccessService service = new CredentialAccessService(
            List.of(provider),
            new SandboxSecretPort() {
                @Override
                public void attach(String sandbox, String host, String envVar, String placeholder, String value) {
                    attached.add(sandbox + " " + placeholder);
                }

                @Override
                public void detach(String sandbox, String placeholder) {
                }
            },
            new CredentialStore() {
                private Saved saved = Saved.empty();

                @Override
                public Saved load() {
                    return saved;
                }

                @Override
                public void save(Saved state) {
                    saved = state;
                }
            },
            (sandbox, host, reason) -> { },
            Clock.systemUTC(),
            false);

    /** A pending request for {@code read_project} and {@code push_code} on {@code acme/shop}. */
    public CredentialRequestView pendingRequest(String sandbox) {
        return service.request(sandbox, "id-of-" + sandbox, "gitlab", "acme/shop", List.of("read_project", "push_code"),
                "deploy the shop", 8).request();
    }

    public static final class FakeProvider implements CredentialProvider {

        public static final String MINTED_VALUE_PREFIX = "glpat-minted-secret-";

        public volatile boolean usable = true;
        public volatile boolean failMint;
        private long nextTokenId = 100;

        @Override
        public String name() {
            return "gitlab";
        }

        @Override
        public ProviderStatus status() {
            return usable
                    ? new ProviderStatus(true, "https://gitlab.com", "gitlab.com", "glab", "fabian", null)
                    : new ProviderStatus(false, "https://gitlab.com", "gitlab.com", "none", null,
                            "glab is not logged in to gitlab.com");
        }

        @Override
        public String instanceHost() {
            return "gitlab.com";
        }

        @Override
        public String apiUrl() {
            return "https://gitlab.com/api/v4";
        }

        @Override
        public ProviderStatus configure(String url, String tokenCommand) {
            if (WORKING_COMMAND.equals(tokenCommand)) {
                usable = true;
                return new ProviderStatus(true, url, "gitlab.com", "command", "fabian", null);
            }
            return new ProviderStatus(false, url, "gitlab.com", "none", null, "the token command printed nothing");
        }

        @Override
        public PermissionCatalog catalog() {
            return new PermissionCatalog(List.of(
                    permission("read_project", "Read project metadata"),
                    permission("push_code", "Push to the repository"),
                    permission("download_code", "Clone and pull the repository")));
        }

        private static Permission permission(String name, String description) {
            return new Permission(name, "read", "project", "Project", "A project", "code", "Code",
                    description, Set.of("PROJECT"));
        }

        @Override
        public ResourceRef describe(String path) {
            return new ResourceRef(path, ResourceKind.PROJECT, 42, "https://gitlab.com/" + path);
        }

        @Override
        public synchronized MintedToken mint(Scope scope, Instant expiresAt, String tokenName) {
            if (failMint) {
                throw new ProviderException("GitLab answered 500 to the token request");
            }
            long id = nextTokenId++;
            return new MintedToken(id, MINTED_VALUE_PREFIX + id, true);
        }

        @Override
        public void revoke(long tokenId) {
        }
    }
}
