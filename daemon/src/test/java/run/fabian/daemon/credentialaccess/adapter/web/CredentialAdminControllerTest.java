package run.fabian.daemon.credentialaccess.adapter.web;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.Javalin;
import io.javalin.json.JavalinJackson;
import io.javalin.testtools.JavalinTest;
import io.javalin.testtools.Response;
import org.junit.jupiter.api.Test;
import run.fabian.daemon.credentialaccess.api.CredentialRequestStatus;
import run.fabian.daemon.credentialaccess.api.CredentialRequestView;
import run.fabian.daemon.networkaccess.adapter.web.JsonSupport;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CredentialAdminControllerTest {

    private final CredentialServiceFixture fixture = new CredentialServiceFixture();

    private Javalin newApp() {
        return Javalin.create(config -> {
            config.jsonMapper(new JavalinJackson(JsonSupport.MAPPER, false));
            new CredentialAdminController(fixture.service).registerRoutes(config.routes);
        });
    }

    private static HttpRequest.BodyPublisher json(String body) {
        return HttpRequest.BodyPublishers.ofString(body);
    }

    private static JsonNode body(Response response) throws Exception {
        return JsonSupport.MAPPER.readTree(response.body().string());
    }

    private static String inHours(long hours) {
        return Instant.now().plus(Duration.ofHours(hours)).toString();
    }

    @Test
    void listsPendingThenApprovesASubsetWithAnExpiryAndRefusesASecondDecision() throws Exception {
        CredentialRequestView request = fixture.pendingRequest("sandbox-1");
        String expiresAt = inHours(2);

        JavalinTest.test(newApp(), (server, client) -> {
            Response list = client.get("/api/credential-requests?status=pending");
            assertEquals(200, list.code());
            JsonNode pending = body(list);
            assertEquals(1, pending.size());
            assertEquals(request.id().toString(), pending.get(0).get("id").asText());
            assertEquals("acme/shop", pending.get(0).get("resource").get("path").asText());
            assertEquals("project", pending.get(0).get("resource").get("kind").asText());
            assertEquals("Read project metadata", pending.get(0).get("requested").get(0).get("description").asText());

            Response approve = client.request("/api/credential-requests/" + request.id() + "/approve",
                    b -> b.post(json("{\"permissions\":[\"read_project\"],\"expiresAt\":\"" + expiresAt
                            + "\",\"decidedBy\":\"fabian\"}")));
            assertEquals(200, approve.code());
            JsonNode approved = body(approve);
            assertEquals("APPROVED", approved.get("status").asText());
            assertEquals("[\"read_project\"]", approved.get("granted").toString());
            assertEquals(Instant.parse(expiresAt), Instant.parse(approved.get("grantedExpiresAt").asText()));

            Response again = client.request("/api/credential-requests/" + request.id() + "/deny",
                    b -> b.post(json("{}")));
            assertEquals(409, again.code());

            Response credentials = client.get("/api/credentials");
            assertEquals(200, credentials.code());
            String credentialsBody = credentials.body().string();
            JsonNode held = JsonSupport.MAPPER.readTree(credentialsBody);
            assertEquals(1, held.size());
            assertEquals("sandbox-1", held.get(0).get("sandbox").asText());
            assertEquals(1, held.get(0).get("generation").asInt());
            assertEquals("active", held.get(0).get("state").asText());
            assertFalse(credentialsBody.contains(CredentialServiceFixture.FakeProvider.MINTED_VALUE_PREFIX), credentialsBody);
        });
    }

    @Test
    void approveWithoutBodyGrantsEverythingRequested() throws Exception {
        CredentialRequestView request = fixture.pendingRequest("sandbox-1");

        JavalinTest.test(newApp(), (server, client) -> {
            Response approve = client.request("/api/credential-requests/" + request.id() + "/approve",
                    b -> b.post(json("")));
            assertEquals(200, approve.code());
            JsonNode granted = body(approve).get("granted");
            assertEquals(2, granted.size());
            assertTrue(granted.toString().contains("\"read_project\"") && granted.toString().contains("\"push_code\""),
                    granted.toString());
        });
    }

    @Test
    void approveWithoutExpiryThatWouldExtendHeldRightsIs409DecideInDashboard() throws Exception {
        CredentialRequestView first = fixture.pendingRequest("sandbox-1");
        fixture.service.approve(first.id(), java.util.List.of("read_project"), Instant.now().plusSeconds(61), "fabian");
        CredentialRequestView second = fixture.pendingRequest("sandbox-1");
        Thread.sleep(1500); // the held credential now expires in less than a minute

        JavalinTest.test(newApp(), (server, client) -> {
            Response approve = client.request("/api/credential-requests/" + second.id() + "/approve",
                    b -> b.post(json("{\"decidedBy\":\"notification\"}")));
            assertEquals(409, approve.code());
            JsonNode answer = body(approve);
            assertEquals("decide-in-dashboard", answer.get("code").asText());
            assertTrue(answer.get("error").asText().contains("decide in the dashboard"), answer.toString());
            assertPending(second);
        });
    }

    @Test
    void permissionsOutsideTheRequestAre400AndTheRequestStaysPending() throws Exception {
        CredentialRequestView request = fixture.pendingRequest("sandbox-1");

        JavalinTest.test(newApp(), (server, client) -> {
            Response approve = client.request("/api/credential-requests/" + request.id() + "/approve",
                    b -> b.post(json("{\"permissions\":[\"read_project\",\"download_code\"]}")));
            assertEquals(400, approve.code());
            assertTrue(body(approve).get("error").asText().contains("download_code"));
            assertPending(request);
        });
    }

    @Test
    void anExpiryBeyondSevenDaysIs400() {
        CredentialRequestView request = fixture.pendingRequest("sandbox-1");

        JavalinTest.test(newApp(), (server, client) -> {
            Response approve = client.request("/api/credential-requests/" + request.id() + "/approve",
                    b -> b.post(json("{\"expiresAt\":\"" + inHours(7 * 24 + 1) + "\"}")));
            assertEquals(400, approve.code());
            assertPending(request);
        });
    }

    @Test
    void anExpiryThatIsNoInstantIs400() {
        CredentialRequestView request = fixture.pendingRequest("sandbox-1");

        JavalinTest.test(newApp(), (server, client) -> {
            Response approve = client.request("/api/credential-requests/" + request.id() + "/approve",
                    b -> b.post(json("{\"expiresAt\":\"tomorrow\"}")));
            assertEquals(400, approve.code());
            assertPending(request);
        });
    }

    @Test
    void unknownIdIs404AndAMalformedIdIs400() {
        JavalinTest.test(newApp(), (server, client) -> {
            assertEquals(404, client.request("/api/credential-requests/" + UUID.randomUUID() + "/approve",
                    b -> b.post(json("{}"))).code());
            assertEquals(404, client.request("/api/credential-requests/" + UUID.randomUUID() + "/deny",
                    b -> b.post(json("{}"))).code());
            assertEquals(400, client.request("/api/credential-requests/not-a-uuid/approve",
                    b -> b.post(json("{}"))).code());
        });
    }

    @Test
    void aFailedMintIs502WithTheReasonAndTheRequestStaysPending() throws Exception {
        CredentialRequestView request = fixture.pendingRequest("sandbox-1");
        fixture.provider.failMint = true;

        JavalinTest.test(newApp(), (server, client) -> {
            Response approve = client.request("/api/credential-requests/" + request.id() + "/approve",
                    b -> b.post(json("{}")));
            assertEquals(502, approve.code());
            assertTrue(body(approve).get("error").asText().contains("GitLab answered 500"));
            assertPending(request);
            assertTrue(fixture.attached.isEmpty());

            fixture.provider.failMint = false;
            Response retry = client.request("/api/credential-requests/" + request.id() + "/approve",
                    b -> b.post(json("{}")));
            assertEquals(200, retry.code());
        });
    }

    @Test
    void denyAnswersTheDeniedRequest() throws Exception {
        CredentialRequestView request = fixture.pendingRequest("sandbox-2");

        JavalinTest.test(newApp(), (server, client) -> {
            Response deny = client.request("/api/credential-requests/" + request.id() + "/deny",
                    b -> b.post(json("{\"decidedBy\":\"fabian\"}")));
            assertEquals(200, deny.code());
            JsonNode denied = body(deny);
            assertEquals("DENIED", denied.get("status").asText());
            assertEquals("fabian", denied.get("decidedBy").asText());
            assertTrue(fixture.attached.isEmpty());
        });
    }

    @Test
    void providerStatusAndSetup() throws Exception {
        fixture.provider.usable = false;

        JavalinTest.test(newApp(), (server, client) -> {
            Response status = client.get("/api/providers/gitlab");
            assertEquals(200, status.code());
            JsonNode unusable = body(status);
            assertFalse(unusable.get("usable").asBoolean());
            assertEquals("glab is not logged in to gitlab.com", unusable.get("problem").asText());

            Response failing = client.request("/api/providers/gitlab",
                    b -> b.post(json("{\"url\":\"https://gitlab.com\",\"tokenCommand\":\"false\"}")));
            assertEquals(400, failing.code());
            assertEquals("the token command printed nothing", body(failing).get("problem").asText());

            Response missing = client.request("/api/providers/gitlab", b -> b.post(json("{\"url\":\"https://gitlab.com\"}")));
            assertEquals(400, missing.code());

            Response working = client.request("/api/providers/gitlab",
                    b -> b.post(json("{\"url\":\"https://gitlab.com\",\"tokenCommand\":\""
                            + CredentialServiceFixture.WORKING_COMMAND + "\"}")));
            assertEquals(200, working.code());
            JsonNode usable = body(working);
            assertTrue(usable.get("usable").asBoolean());
            assertEquals("command", usable.get("source").asText());

            assertEquals(404, client.get("/api/providers/bitbucket").code());
        });
    }

    private void assertPending(CredentialRequestView request) {
        assertEquals(CredentialRequestStatus.PENDING,
                fixture.service.getStatus(request.id()).orElseThrow().status());
    }
}
