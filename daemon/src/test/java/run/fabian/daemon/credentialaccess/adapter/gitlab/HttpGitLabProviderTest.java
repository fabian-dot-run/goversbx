package run.fabian.daemon.credentialaccess.adapter.gitlab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import run.fabian.daemon.credentialaccess.application.port.ProviderException;
import run.fabian.daemon.credentialaccess.application.port.ProviderStatus;
import run.fabian.daemon.credentialaccess.application.port.ResourceNotFoundException;
import run.fabian.daemon.credentialaccess.domain.MintedToken;
import run.fabian.daemon.credentialaccess.domain.Permission;
import run.fabian.daemon.credentialaccess.domain.PermissionCatalog;
import run.fabian.daemon.credentialaccess.domain.ResourceKind;
import run.fabian.daemon.credentialaccess.domain.ResourceRef;
import run.fabian.daemon.credentialaccess.domain.Scope;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpGitLabProviderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HOST = "gitlab.example";
    /** The user's token; must never show up in an exception message or a status. */
    private static final String USER_TOKEN = "SENTINEL-user-token-4711";
    private static final String REFRESHED_TOKEN = "SENTINEL-refreshed-token-0815";
    private static final Instant NOW = Instant.parse("2026-11-24T12:00:00Z");
    private static final ResourceRef PROJECT = new ResourceRef("acme/shop", ResourceKind.PROJECT, 11, "https://x/acme/shop");
    private static final ResourceRef GROUP = new ResourceRef("acme", ResourceKind.GROUP, 22, "https://x/acme");

    @TempDir
    Path dir;

    private final MutableClock clock = new MutableClock(NOW);
    private FakeGlab glab;
    private FakeGitLab gitlab;
    private Path settingsFile;
    private Path state;

    @BeforeEach
    void setUp() throws IOException {
        glab = FakeGlab.create(dir, HOST, USER_TOKEN);
        gitlab = FakeGitLab.start(USER_TOKEN)
                .answer("GET /api/v4/user", 200, "{\"id\":1,\"username\":\"fabian\"}");
        settingsFile = dir.resolve("config/gitlab.properties");
        state = Files.createDirectories(dir.resolve("state"));
    }

    @AfterEach
    void tearDown() {
        gitlab.close();
    }

    private HttpGitLabProvider provider() {
        return provider(glab.binary().toString());
    }

    private HttpGitLabProvider provider(String glabBinary) {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        return new HttpGitLabProvider(glabBinary, settingsFile, gitlab.url(), state, http, clock);
    }

    /** Without GOVERSBX_GITLAB_URL: https only, the instance from glab's host. */
    private HttpGitLabProvider providerWithoutOverride() {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        return new HttpGitLabProvider(glab.binary().toString(), settingsFile, null, state, http, clock);
    }

    // --- token source and status --------------------------------------------------------------

    @Test
    void status_is_usable_with_glabs_token_and_names_the_user() {
        ProviderStatus status = provider().status();

        assertEquals(new ProviderStatus(true, gitlab.url(), "127.0.0.1", "glab", "fabian", null), status);
        assertEquals("Bearer " + USER_TOKEN, gitlab.requests("GET /api/v4/user").getFirst().authorization());
        assertTrue(glab.calls().contains("config get token --host " + HOST), glab.calls().toString());
    }

    @Test
    void without_glab_and_without_setup_there_is_no_token_source() {
        ProviderStatus status = provider(dir.resolve("no-such-glab").toString()).status();

        assertFalse(status.usable());
        assertEquals("none", status.source());
        assertTrue(status.problem().contains("glab is not installed"), status.problem());
        assertTrue(gitlab.requests().isEmpty());
    }

    @Test
    void glab_that_prints_no_token_is_not_logged_in() {
        glab.token("").authStatus(HOST + "\n  x " + HOST + ": api call failed\n");

        ProviderStatus status = provider().status();

        assertFalse(status.usable());
        assertEquals("none", status.source());
        assertTrue(status.problem().contains("not logged in to " + HOST), status.problem());
    }

    @Test
    void a_token_in_the_keyring_is_read_from_auth_status_show_token() {
        glab.token("").authStatus(HOST + "\n"
                + "  ✓ Logged in to " + HOST + " as fabian (keyring)\n"
                + "  ✓ Git operations for " + HOST + " configured to use https protocol.\n"
                + "  ✓ API calls for " + HOST + " are made over https protocol.\n"
                + "  ✓ REST API Endpoint: https://" + HOST + "/api/v4/\n"
                + "  ✓ Token found: " + USER_TOKEN + "\n");

        ProviderStatus status = provider().status();

        assertTrue(status.usable(), status.toString());
        assertTrue(glab.calls().contains("auth status --hostname " + HOST + " --show-token"), glab.calls().toString());
        assertEquals("Bearer " + USER_TOKEN, gitlab.requests("GET /api/v4/user").getFirst().authorization());
    }

    @Test
    void a_masked_token_line_is_no_token() {
        assertNull(CommandTokenSource.tokenFromAuthStatus("  ✓ Token found: **************\n"));
        assertNull(CommandTokenSource.tokenFromAuthStatus("  ✓ Token scopes: 'api', 'write_repository'\n"));
    }

    @Test
    void glab_runs_in_the_state_dir_and_takes_the_host_from_its_global_config_only() throws IOException {
        // The fake answers `config get host` without -g with another host, like a repo-local config would.
        assertEquals(HOST, providerWithoutOverride().instanceHost());

        assertTrue(provider().status().usable());

        assertTrue(glab.calls().contains("config get host -g"), glab.calls().toString());
        assertFalse(glab.calls().contains("config get host"), glab.calls().toString());
        assertTrue(glab.calls().contains("config get token --host " + HOST), glab.calls().toString());
        assertEquals(Set.of(state.toRealPath().toString()), Set.copyOf(glab.workingDirectories()));
    }

    @Test
    void the_instance_host_is_the_override_urls_host() {
        assertEquals("127.0.0.1", provider().instanceHost());
    }

    // --- refresh -------------------------------------------------------------------------------

    @Test
    void a_token_close_to_expiry_is_refreshed_through_glab_before_the_call() {
        glab.expiry(offsetTime(NOW.plus(Duration.ofMinutes(2))))
                .tokenAfterRefresh(REFRESHED_TOKEN, offsetTime(NOW.plus(Duration.ofHours(2))));
        gitlab.accept(REFRESHED_TOKEN);

        ProviderStatus status = provider().status();

        assertTrue(status.usable(), status.toString());
        assertEquals(1, glab.refreshes());
        assertTrue(glab.calls().contains("api user --hostname " + HOST), glab.calls().toString());
        assertEquals(List.of("Bearer " + REFRESHED_TOKEN),
                gitlab.requests().stream().map(FakeGitLab.Request::authorization).toList());
    }

    @Test
    void an_expired_token_is_refreshed_before_the_call() {
        glab.expiry(offsetTime(NOW.minus(Duration.ofMinutes(30)))).tokenAfterRefresh(REFRESHED_TOKEN, null);
        gitlab.accept(REFRESHED_TOKEN);

        assertTrue(provider().status().usable());
        assertEquals(1, glab.refreshes());
        assertEquals(1, gitlab.requests().size());
    }

    @Test
    void a_token_far_from_expiry_causes_no_glab_refresh() {
        glab.expiry(offsetTime(NOW.plus(Duration.ofHours(2))));

        assertTrue(provider().status().usable());
        assertEquals(0, glab.refreshes());
        assertEquals(1, gitlab.requests().size());
    }

    @Test
    void a_401_refreshes_once_and_retries_with_the_new_token() {
        glab.tokenAfterRefresh(REFRESHED_TOKEN, null);
        gitlab.accept(REFRESHED_TOKEN);

        assertTrue(provider().status().usable());
        assertEquals(1, glab.refreshes());
        assertEquals(List.of("Bearer " + USER_TOKEN, "Bearer " + REFRESHED_TOKEN),
                gitlab.requests().stream().map(FakeGitLab.Request::authorization).toList());
    }

    @Test
    void a_second_401_ends_with_not_accepted_and_no_loop() {
        gitlab.accept("some-other-token");
        HttpGitLabProvider provider = provider();

        ProviderException e = assertThrows(ProviderException.class, () -> provider.describe("acme/shop"));

        assertEquals("the GitLab token from glab is not accepted", e.getMessage());
        assertEquals(1, glab.refreshes());
        assertEquals(2, gitlab.requests().size());

        ProviderStatus status = provider.status();
        assertFalse(status.usable());
        assertEquals("glab", status.source());
        assertEquals("the GitLab token from glab is not accepted", status.problem());
        assertFalse(status.toString().contains(USER_TOKEN));
    }

    // --- describe ------------------------------------------------------------------------------

    @Test
    void describe_finds_a_project() {
        gitlab.answer("GET /api/v4/projects/acme%2Fshop", 200,
                "{\"id\":11,\"path_with_namespace\":\"acme/shop\",\"web_url\":\"https://gitlab.example/acme/shop\"}");

        ResourceRef ref = provider().describe("acme/shop");

        assertEquals(ResourceKind.PROJECT, ref.kind());
        assertEquals(11, ref.id());
        assertEquals("acme/shop", ref.path());
        assertEquals("https://gitlab.example/acme/shop", ref.webUrl());
        assertTrue(gitlab.requests("GET /api/v4/groups/acme%2Fshop").isEmpty());
    }

    @Test
    void describe_falls_back_to_a_group_when_there_is_no_such_project() {
        gitlab.answer("GET /api/v4/projects/acme%2Fteam", 404, "{\"message\":\"404 Project Not Found\"}")
                .answer("GET /api/v4/groups/acme%2Fteam", 200,
                        "{\"id\":22,\"full_path\":\"acme/team\",\"web_url\":\"https://gitlab.example/groups/acme/team\"}");

        ResourceRef ref = provider().describe("acme/team");

        assertEquals(ResourceKind.GROUP, ref.kind());
        assertEquals(22, ref.id());
        assertEquals("acme/team", ref.path());
        assertEquals("https://gitlab.example/groups/acme/team", ref.webUrl());
    }

    @Test
    void describe_of_neither_project_nor_group_is_not_found() {
        gitlab.answer("GET /api/v4/projects/acme%2Fnope", 404, "{\"message\":\"404 Project Not Found\"}")
                .answer("GET /api/v4/groups/acme%2Fnope", 404, "{\"message\":\"404 Group Not Found\"}");

        assertThrows(ResourceNotFoundException.class, () -> provider().describe("acme/nope"));
    }

    @Test
    void describe_refuses_paths_that_are_not_plain_project_or_group_paths_without_a_call() {
        HttpGitLabProvider provider = provider();
        for (String path : List.of("", ".", "..", "acme/..", "../acme", "acme/./shop", "acme//shop", "/acme",
                "acme/", "acme shop", "acme/shop?x=1", "acme%2Fshop", "äcme")) {
            ResourceNotFoundException e = assertThrows(ResourceNotFoundException.class, () -> provider.describe(path),
                    path);
            assertTrue(e.getMessage().contains("not a project or group path"), e.getMessage());
        }
        assertTrue(gitlab.requests().isEmpty(), gitlab.requests().toString());
        assertTrue(HttpGitLabProvider.isResourcePath("acme/sub.group/my_shop-2"));
    }

    @Test
    void describe_needs_an_object_with_a_positive_id() {
        gitlab.answer("GET /api/v4/projects/acme%2Flist", 200, "[{\"id\":1}]")
                .answer("GET /api/v4/projects/acme%2Fnoid", 200, "{\"path_with_namespace\":\"acme/noid\"}")
                .answer("GET /api/v4/projects/acme%2Fzero", 404, "{\"message\":\"404 Project Not Found\"}")
                .answer("GET /api/v4/groups/acme%2Fzero", 200, "{\"id\":0,\"full_path\":\"acme/zero\"}");
        HttpGitLabProvider provider = provider();

        for (String path : List.of("acme/list", "acme/noid", "acme/zero")) {
            ProviderException e = assertThrows(ProviderException.class, () -> provider.describe(path), path);
            assertTrue(e.getMessage().contains("without a project or group id"), e.getMessage());
        }
    }

    // --- mint and revoke -----------------------------------------------------------------------

    @Test
    void mint_sends_one_granular_scope_per_resource_and_the_day_after_expiry() throws IOException {
        gitlab.answer("POST /api/v4/user/personal_access_tokens", 201,
                "{\"id\":99,\"name\":\"goversbx-box-1\",\"token\":\"MINTED-SENTINEL\",\"active\":true}");
        Scope scope = Scope.of(PROJECT, List.of("push_code", "download_code")).plus(GROUP, List.of("read_project"));

        MintedToken token = provider().mint(scope, Instant.parse("2026-11-30T23:30:00Z"), "goversbx-box-1");

        assertEquals(new MintedToken(99, "MINTED-SENTINEL", true), token);
        FakeGitLab.Request request = gitlab.requests("POST /api/v4/user/personal_access_tokens").getFirst();
        assertEquals("Bearer " + USER_TOKEN, request.authorization());
        JsonNode body = JSON.readTree(request.body());
        assertEquals("goversbx-box-1", body.path("name").asText());
        assertTrue(body.path("description").isTextual());
        assertEquals("2026-12-01", body.path("expires_at").asText());
        assertEquals(JSON.readTree("""
                [{"access":"selected_memberships","permissions":["download_code","push_code"],"project_ids":[11]},
                 {"access":"selected_memberships","permissions":["read_project"],"group_ids":[22]}]
                """), body.path("granular_scopes"));
    }

    @Test
    void an_inactive_mint_is_passed_on_as_inactive() {
        gitlab.answer("POST /api/v4/user/personal_access_tokens", 201,
                "{\"id\":100,\"token\":\"MINTED-SENTINEL\",\"active\":false}");

        MintedToken token = provider().mint(Scope.of(PROJECT, List.of("read_project")), NOW, "goversbx-box-2");

        assertEquals(100, token.id());
        assertFalse(token.active());
    }

    @Test
    void a_refused_mint_names_status_and_gitlabs_message() {
        gitlab.answer("POST /api/v4/user/personal_access_tokens", 400,
                "{\"message\":{\"expires_at\":[\"must be in the future\"]}}");

        ProviderException e = assertThrows(ProviderException.class,
                () -> provider().mint(Scope.of(PROJECT, List.of("read_project")), NOW, "goversbx-box-3"));

        assertTrue(e.getMessage().contains("HTTP 400"), e.getMessage());
        assertTrue(e.getMessage().contains("must be in the future"), e.getMessage());
        assertFalse(e.getMessage().contains(USER_TOKEN));
        assertFalse(e.getMessage().contains("granular_scopes"), e.getMessage());
    }

    @Test
    void a_created_token_without_a_value_is_revoked_and_fails() {
        gitlab.answer("POST /api/v4/user/personal_access_tokens", 201, "{\"id\":99,\"active\":true}")
                .answer("DELETE /api/v4/personal_access_tokens/99", 204, "");

        ProviderException e = assertThrows(ProviderException.class,
                () -> provider().mint(Scope.of(PROJECT, List.of("read_project")), NOW, "goversbx-box-4"));

        assertTrue(e.getMessage().contains("it was revoked"), e.getMessage());
        assertEquals(1, gitlab.requests("DELETE /api/v4/personal_access_tokens/99").size());
    }

    @Test
    void revoke_is_idempotent_and_reports_other_failures() {
        gitlab.answer("DELETE /api/v4/personal_access_tokens/99", 204, "")
                .answer("DELETE /api/v4/personal_access_tokens/100", 404, "{\"message\":\"404 Not Found\"}")
                .answer("DELETE /api/v4/personal_access_tokens/101", 500, "{\"message\":\"500 Internal Server Error\"}");
        HttpGitLabProvider provider = provider();

        provider.revoke(99);
        provider.revoke(100);
        ProviderException e = assertThrows(ProviderException.class, () -> provider.revoke(101));

        assertTrue(e.getMessage().contains("HTTP 500"), e.getMessage());
        assertFalse(e.getMessage().contains(USER_TOKEN));
        assertEquals(1, gitlab.requests("DELETE /api/v4/personal_access_tokens/99").size());
    }

    // --- catalog -------------------------------------------------------------------------------

    @Test
    void the_catalog_is_parsed_and_cached_for_a_day() throws IOException {
        gitlab.answer("POST /api/graphql", 200, """
                {"data":{"accessTokenPermissions":[
                  {"name":"read_project","action":"read","resource":"project","resourceName":"Project",
                   "resourceDescription":"A project","category":"project","categoryName":"Project",
                   "description":"Read a project","boundaries":["GROUP","PROJECT"]},
                  {"name":"push_code","action":"push","resource":"code","resourceName":"Code",
                   "resourceDescription":"Repository code","category":"repository","categoryName":"Repository",
                   "description":"Push code","boundaries":["PROJECT"]}
                ]}}
                """);
        HttpGitLabProvider provider = provider();

        PermissionCatalog catalog = provider.catalog();

        assertEquals(new Permission("push_code", "push", "code", "Code", "Repository code", "repository",
                "Repository", "Push code", Set.of("PROJECT")), catalog.find("push_code").orElseThrow());
        assertEquals(Set.of("GROUP", "PROJECT"), catalog.find("read_project").orElseThrow().boundaries());
        assertEquals(List.of("project", "repository"), List.copyOf(catalog.byCategory().keySet()));
        JsonNode query = JSON.readTree(gitlab.requests("POST /api/graphql").getFirst().body());
        assertTrue(query.path("query").asText().contains("accessTokenPermissions"));

        clock.advance(Duration.ofHours(23));
        assertEquals(catalog, provider.catalog());
        assertEquals(1, gitlab.requests("POST /api/graphql").size());

        clock.advance(Duration.ofHours(2));
        provider.catalog();
        assertEquals(2, gitlab.requests("POST /api/graphql").size());
    }

    @Test
    void catalog_entries_without_category_or_resource_are_skipped() {
        gitlab.answer("POST /api/graphql", 200, """
                {"data":{"accessTokenPermissions":[
                  {"name":"read_project","action":"read","resource":"project","resourceName":"Project",
                   "category":"project","categoryName":"Project","description":"Read","boundaries":["PROJECT"]},
                  {"name":"no_category","action":"x","resource":"project","boundaries":["PROJECT"]},
                  {"name":"no_resource","action":"x","category":"project","boundaries":["PROJECT"]}
                ]}}
                """);

        PermissionCatalog catalog = provider().catalog();

        assertEquals(List.of("read_project"), catalog.permissions().stream().map(Permission::name).toList());
        assertEquals(List.of("project"), List.copyOf(catalog.byCategory().keySet()));
    }

    // --- configure -----------------------------------------------------------------------------

    @Test
    void configure_saves_a_working_command_and_switches_to_it() throws IOException {
        String command = tokenCommand("SENTINEL-command-token");
        gitlab.accept("SENTINEL-command-token");

        ProviderStatus status = provider().configure(gitlab.url() + "/", command);

        assertTrue(status.usable(), status.toString());
        assertEquals("command", status.source());
        assertEquals("fabian", status.user());
        String saved = Files.readString(settingsFile);
        assertTrue(saved.contains("url=http\\://127.0.0.1\\:"), saved);
        assertTrue(saved.contains("tokenCommand="), saved);
        assertFalse(saved.contains("SENTINEL-command-token"), saved);
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(settingsFile));

        int glabCallsBefore = glab.calls().size();
        assertEquals("command", provider().status().source());
        assertEquals(glabCallsBefore, glab.calls().size(), "glab is no longer asked once a command is set up");
    }

    @Test
    void configure_saves_nothing_when_the_command_token_is_refused() throws IOException {
        String command = tokenCommand("SENTINEL-wrong-token");

        ProviderStatus status = provider().configure(gitlab.url(), command);

        assertFalse(status.usable());
        assertEquals("the GitLab token from the configured token command is not accepted", status.problem());
        assertFalse(Files.exists(settingsFile));
        assertEquals("glab", provider().status().source());
    }

    @Test
    void configure_saves_nothing_when_the_command_fails() {
        ProviderStatus status = provider().configure(gitlab.url(), dir.resolve("no-such-command") + " arg");

        assertFalse(status.usable());
        assertFalse(Files.exists(settingsFile));
    }

    @Test
    void the_setup_url_must_be_https_without_the_test_override() throws IOException {
        String command = tokenCommand(USER_TOKEN);
        HttpGitLabProvider provider = providerWithoutOverride();

        ProviderStatus status = provider.configure(gitlab.url(), command);

        assertFalse(status.usable());
        assertTrue(status.problem().contains("https"), status.problem());
        assertFalse(Files.exists(settingsFile));
        assertTrue(gitlab.requests().isEmpty(), "the token never goes out over plain http");

        // A hand-edited setup with an http URL is refused too.
        Files.createDirectories(settingsFile.getParent());
        Files.writeString(settingsFile, "url=" + gitlab.url().replace(":", "\\:") + "\ntokenCommand=" + command + "\n");
        ProviderStatus saved = provider.status();
        assertFalse(saved.usable());
        assertTrue(saved.problem().contains("not an https URL"), saved.problem());
        assertTrue(gitlab.requests().isEmpty());
    }

    @Test
    void the_token_command_runs_in_the_state_dir() throws IOException {
        Path tokenFile = dir.resolve("token.txt");
        Files.writeString(tokenFile, "SENTINEL-command-token\n");
        Path script = dir.resolve("print-token-and-cwd");
        Files.writeString(script, "#!/bin/sh\npwd -P > \"$2\"\ncat \"$1\"\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        gitlab.accept("SENTINEL-command-token");

        ProviderStatus status = provider().configure(gitlab.url(), script + " " + tokenFile + " " + dir.resolve("cwd"));

        assertTrue(status.usable(), status.toString());
        assertEquals(state.toRealPath().toString(), Files.readString(dir.resolve("cwd")).trim());
    }

    @Test
    void token_command_output_other_than_one_line_of_visible_ascii_is_no_token_and_never_shown() throws IOException {
        for (String output : List.of("SENTINEL-first-line\nSENTINEL-second-line", "SENTINEL with space",
                "SENTINEL-tab\tx", "SENTINEL-ümlaut")) {
            Path tokenFile = dir.resolve("token.txt");
            Files.writeString(tokenFile, output + "\n");
            Path script = dir.resolve("print-token");
            Files.writeString(script, "#!/bin/sh\ncat \"$1\"\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));

            ProviderStatus status = provider().configure(gitlab.url(), script + " " + tokenFile);

            assertFalse(status.usable(), output);
            assertTrue(status.problem().contains("something other than a token"), status.problem());
            assertFalse(status.toString().contains("SENTINEL"), status.toString());
        }
        assertTrue(gitlab.requests().isEmpty(), "nothing is sent with such a token");
    }

    @Test
    void glab_output_other_than_a_token_is_no_token_and_never_shown() {
        glab.token("SENTINEL-line-one\nSENTINEL-line-two");

        ProviderStatus status = provider().status();

        assertFalse(status.usable());
        assertTrue(status.problem().contains("something other than a token"), status.problem());
        assertFalse(status.toString().contains("SENTINEL"), status.toString());
        assertTrue(gitlab.requests().isEmpty());
    }

    @Test
    void an_invalid_header_value_becomes_a_provider_exception_without_the_value() {
        ProviderException e = assertThrows(ProviderException.class, () -> HttpGitLabProvider.authorized(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://gitlab.example/api/v4/user")),
                "SENTINEL-token\r\nX-Injected: 1", "https://gitlab.example"));

        assertFalse(e.getMessage().contains("SENTINEL"), e.getMessage());
    }

    /** A command line printing {@code token} from a file - the token itself is not in the argv. */
    private String tokenCommand(String token) throws IOException {
        Path tokenFile = dir.resolve("token.txt");
        Files.writeString(tokenFile, token + "\n");
        Path script = dir.resolve("print-token");
        Files.writeString(script, "#!/bin/sh\ncat \"$1\"\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script + " " + tokenFile;
    }

    private static String offsetTime(Instant instant) {
        return ZonedDateTime.ofInstant(instant, ZoneOffset.ofHours(1)).toOffsetDateTime().toString();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
