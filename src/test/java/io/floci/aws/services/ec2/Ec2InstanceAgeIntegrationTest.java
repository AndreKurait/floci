package io.floci.aws.services.ec2;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The opt-in call that moves an instance's launch back: what it changes, and whom it refuses. */
@QuarkusTest
@TestProfile(Ec2InstanceAgeIntegrationTest.InstanceAge.class)
class Ec2InstanceAgeIntegrationTest {

    public static class InstanceAge extends ValidateSignaturesProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(super.getConfigOverrides());
            settings.put("floci.services.ec2.instance-age-for-tests", "true");
            return settings;
        }
    }

    private static final String QUARTER = "{\"seconds\": 900}";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private String instance;

    @BeforeEach
    void launch() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1, Apache5HttpClient.builder(),
                endpoint);
        instance = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023").instanceType("t3.micro")
                .minCount(1).maxCount(1)).instances().getFirst().instanceId();
    }

    @AfterEach
    void terminate() {
        ec2.terminateInstances(request -> request.instanceIds(instance));
        ec2.close();
    }

    @Test
    void theLaunchIsEarlierAndNothingElseChanges() throws Exception {
        Instance before = described();
        Instant earlier = before.launchTime().minusSeconds(900);

        age(signer("ec2"), instance, QUARTER).then().statusCode(200)
                .body("instanceId", equalTo(instance)).body("launchTime", equalTo(earlier.toString()));

        assertEquals(before.toBuilder().launchTime(earlier).build(), described());
        try (Ec2Client role = AwsTestClients.create(Ec2Client.builder(), session("000000000000"), Region.US_EAST_1,
                Apache5HttpClient.builder(), endpoint)) {
            assertEquals(earlier, described(role).launchTime(), "Another caller of the account reads it, too");
        }
        String launched = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
                .format(earlier);
        List<String> found = ec2.describeInstances(request -> request.filters(filter -> filter.name("launch-time")
                        .values(launched))).reservations().stream()
                .flatMap(reservation -> reservation.instances().stream()).map(Instance::instanceId).toList();
        assertEquals(List.of(instance), found);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"{}", "{\"seconds\": 0}", "{\"seconds\": -900}", "{\"seconds\": 1.5}",
            "{\"seconds\": \"900\"}", "{\"seconds\": 9223372036854775807}"})
    void onlyAWholeNumberOfSecondsIsTaken(String body) throws Exception {
        Instance before = described();

        age(signer("ec2"), instance, body).then().statusCode(400);

        assertEquals(before, described());
    }

    @Test
    void anotherCallerIsRefusedAndTheInstanceStaysAsYoung() throws Exception {
        Instance before = described();

        given().contentType("application/json").body(QUARTER).post(endpoint.resolve(path(instance))).then()
                .statusCode(403);
        age(signer("ec2").withSecret("wrong"), instance, QUARTER).then().statusCode(403);
        age(signer("s3"), instance, QUARTER).then().statusCode(403);
        age(signer("ec2").inRegion("eu-west-1"), instance, QUARTER).then().statusCode(404);
        age(callerOfAnotherAccount(), instance, QUARTER).then().statusCode(404);
        age(signer("ec2"), "i-0123456789abcdef0", QUARTER).then().statusCode(404);

        assertEquals(before, described());
    }

    @Test
    void aTerminatedInstanceIsNotFound() throws Exception {
        ec2.terminateInstances(request -> request.instanceIds(instance));

        age(signer("ec2"), instance, QUARTER).then().statusCode(404);
    }

    private Instance described() {
        return described(ec2);
    }

    private Instance described(Ec2Client client) {
        return client.describeInstances(request -> request.instanceIds(instance)).reservations().getFirst().instances()
                .getFirst();
    }

    private Response age(AwsRequestSigner signer, String id, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, "POST", path(id), body, "application/json");
    }

    private AwsRequestSigner callerOfAnotherAccount() {
        AwsSessionCredentials caller = session("111111111111");
        return AwsRequestSigner.signedAs(caller.accessKeyId(), caller.secretAccessKey(), "ec2")
                .withSessionToken(caller.sessionToken());
    }

    /** A session of a role of {@code account}. */
    private AwsSessionCredentials session(String account) {
        String key = "ASIA" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        cleanup.register(() -> iam.unregisterSession(account, key));
        iam.registerSession(key, "session-secret", "session-token", "arn:aws:iam::" + account + ":role/tests",
                Instant.now().plusSeconds(3600), null);
        return AwsSessionCredentials.create(key, "session-secret", "session-token");
    }

    private static AwsRequestSigner signer(String service) {
        return AwsRequestSigner.signedAs("test", "test", service);
    }

    private static String path(String id) {
        return "/_floci/ec2/instances/" + id + "/age";
    }
}
