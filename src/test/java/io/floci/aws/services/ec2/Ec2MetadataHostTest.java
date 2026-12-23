package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * A container Floci did not start asks the metadata server for the role its label names. It is told apart by the address
 * its connection comes from, so nothing it writes into the request gets it the role of another container.
 */
@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataHostTest {

    private static final String CREDENTIALS = "/latest/meta-data/iam/security-credentials/";
    private static final String OTHER = "172.20.0.6";

    private final MetadataHostsFixture docker = new MetadataHostsFixture();
    private Ec2MetadataTestFixture fixture;

    @BeforeEach
    void startServerWithTwoContainers() throws Exception {
        docker.role("web", MetadataHostsFixture.EC2_TRUST);
        docker.role("admin", MetadataHostsFixture.EC2_TRUST);
        docker.run("web", docker.label("web"), Ec2MetadataTestFixture.CALLER_IP);
        docker.run("admin", docker.label("admin"), OTHER);
        fixture = new Ec2MetadataTestFixture();
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        fixture.server().hosts(docker.hosts());
    }

    @AfterEach
    void stopServer() throws Exception {
        fixture.close();
    }

    @Test
    void aContainerReadsWhichHostItIsAndTheCredentialsOfItsRole() throws Exception {
        String token = fixture.putToken("60").body();
        for (String sent : new String[] {null, token}) {
            assertEquals("i-0123456789abcdef0", read("/latest/meta-data/instance-id", sent));
            assertEquals("eu-west-1", read("/latest/meta-data/placement/region", sent));
            assertEquals("eu-west-1a", read("/latest/meta-data/placement/availability-zone", sent));
            JsonObject document = new JsonObject(read("/latest/dynamic/instance-identity/document", sent));
            assertEquals(MetadataHostsFixture.ACCOUNT, document.getString("accountId"));
            assertTrue(read("/latest/meta-data/iam/", sent).contains("security-credentials/"));
            assertEquals("web", read(CREDENTIALS, sent));
            JsonObject credentials = new JsonObject(read(CREDENTIALS + "web", sent));
            assertEquals("Success", credentials.getString("Code"));
            assertTrue(credentials.getString("AccessKeyId").startsWith("ASIA"));
            assertFalse(credentials.getString("Token").isBlank());
            assertEquals(404, fixture.get(CREDENTIALS + "admin", sent).statusCode());
        }
    }

    @Test
    void aHostWithoutARoleReadsWhereItIsAndIsOfferedNoCredentials() throws Exception {
        docker.stop("web");
        docker.run("plain", """
                {"accountId":"111122223333","region":"eu-west-1","instanceId":"i-0123456789abcdef0"}
                """, Ec2MetadataTestFixture.CALLER_IP);

        assertEquals("eu-west-1", read("/latest/meta-data/placement/region", null));
        assertFalse(read("/latest/meta-data/", null).contains("iam/"));
        assertEquals(404, fixture.get(CREDENTIALS, null).statusCode());
        assertEquals(404, fixture.get(CREDENTIALS + "web", null).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Forwarded-For", "Forwarded", "X-Real-IP", "X-Client-IP", "Client-IP", "True-Client-IP",
            "X-Cluster-Client-IP", "X-Original-Forwarded-For", "X-Forwarded-Host", "X-Forwarded", "Via", "From"})
    void aHeaderThatNamesAnotherContainersAddressGetsNothingOfIt(String header) throws Exception {
        String value = "Forwarded".equals(header) ? "for=" + OTHER : OTHER;

        assertEquals("web", with(CREDENTIALS, header, value).body());
        assertEquals(404, with(CREDENTIALS + "admin", header, value).statusCode());

        docker.stop("web");
        assertEquals(404, with(CREDENTIALS, header, value).statusCode());
        assertEquals(404, with(CREDENTIALS + "admin", header, value).statusCode());
    }

    @Test
    void aRelayFlociTrustsNamesNoHostForItsCallers() throws Exception {
        fixture.server().trustForwarder(Ec2MetadataTestFixture.CALLER_IP, OTHER::equals);

        assertEquals(404, fixture.forwarded("GET", CREDENTIALS, OTHER, null).statusCode());
        assertEquals(404, fixture.forwarded("PUT", "/latest/api/token", OTHER, null).statusCode());
    }

    @Test
    void aTokenIsGoodForTheContainerThatAskedForItAlone() throws Exception {
        String token = fixture.putToken("60").body();
        docker.stop("web");
        docker.stop("admin");
        docker.run("admin", docker.label("admin"), Ec2MetadataTestFixture.CALLER_IP);

        assertEquals(401, fixture.get(CREDENTIALS, token).statusCode());
        assertEquals(401, fixture.get(CREDENTIALS + "web", token).statusCode());
        assertEquals("admin", read(CREDENTIALS, null));
    }

    @Test
    void aTokenStaysGoodWhenTheLabelOfItsContainerIsReadAgain() throws Exception {
        String token = fixture.putToken("60").body();
        docker.stop("web");
        assertEquals(404, fixture.get(CREDENTIALS, null).statusCode());
        docker.run("web", docker.label("web"), Ec2MetadataTestFixture.CALLER_IP);

        assertEquals("web", read(CREDENTIALS, token));
    }

    @Test
    void aTokenOfAnInstanceIsNoGoodForAContainerThatGivesItselfTheInstancesId() throws Exception {
        Instance instance = Ec2MetadataTestFixture.instance("i-0123456789abcdef0");
        fixture.server().registerContainer(Ec2MetadataTestFixture.CALLER_IP, instance.getInstanceId(), instance);
        String token = fixture.putToken("60").body();
        fixture.server().unregisterContainer(Ec2MetadataTestFixture.CALLER_IP, instance);

        assertEquals(401, fixture.get("/latest/meta-data/instance-id", token).statusCode());
        assertEquals(200, fixture.get("/latest/meta-data/instance-id", null).statusCode());
    }

    @Test
    void anAddressOfNoContainerGetsNeitherATokenNorCredentials() throws Exception {
        docker.stop("web");

        assertEquals(404, fixture.putToken("60").statusCode());
        assertEquals(404, fixture.get(CREDENTIALS, null).statusCode());
        assertEquals(404, fixture.get(CREDENTIALS + "web", null).statusCode());
    }

    @Test
    void aRoleWhoseTrustPolicyRefusesTheServiceIsAnsweredWithoutCredentials() throws Exception {
        docker.stop("web");
        docker.role("job", MetadataHostsFixture.EC2_TRUST.replace("ec2.", "lambda."));
        docker.run("job", docker.label("job"), Ec2MetadataTestFixture.CALLER_IP);

        JsonObject answer = new JsonObject(read(CREDENTIALS + "job", null));

        assertEquals("AssumeRoleUnauthorizedAccess", answer.getString("Code"));
        assertFalse(answer.containsKey("SecretAccessKey"));
    }

    private String read(String path, String token) throws Exception {
        HttpResponse<String> response = fixture.get(path, token);
        assertEquals(200, response.statusCode(), path);
        return response.body();
    }

    private HttpResponse<String> with(String path, String header, String value) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(HttpRequest.newBuilder(URI.create(fixture.endpoint() + path))
                    .timeout(Duration.ofSeconds(5)).header(header, value).build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
