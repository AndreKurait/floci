package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SsmRequests;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * UpdateInstanceInformation, the SSM Agent's heartbeat, is checked on the node it reports: an {@code instance} or a
 * {@code managed-instance}, the resource types the Service Authorization Reference gives the action.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmHeartbeatIamIntegrationTest {

    private static final String ACCOUNT = "741681410062";
    private static final Region REGION = Region.US_EAST_1;
    private static final String HEARTBEAT = "ssm:UpdateInstanceInformation";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource({"i-, arn:aws:ec2:us-east-1:741681410062:instance/",
            "mi-, arn:aws:ssm:us-east-1:741681410062:managed-instance/"})
    void anAllowOnOneNodeAdmitsItsHeartbeatOnly(String prefix, String arn) {
        String node = node(prefix);
        String other = node(prefix);
        String caller = user(statement("Allow", HEARTBEAT, arn + node));

        assertReported(caller, node);
        assertRefused(caller, other, arn + other);
    }

    @ParameterizedTest
    @CsvSource({"i-, arn:aws:ec2:us-east-1:741681410062:instance/",
            "mi-, arn:aws:ssm:us-east-1:741681410062:managed-instance/"})
    void aDenyOnOneNodeRefusesItsHeartbeatOnly(String prefix, String arn) {
        String node = node(prefix);
        String caller = user(statement("Allow", HEARTBEAT, "*") + "," + statement("Deny", HEARTBEAT, arn + node));

        assertRefused(caller, node, arn + node);
        assertReported(caller, node(prefix));
    }

    /** The agent's own managed policy allows the heartbeat on every node. */
    @Test
    void anAllowOnEveryNodeAdmitsTheHeartbeat() {
        assertReported(user(statement("Allow", HEARTBEAT, "*")), node("i-"));
    }

    private void assertReported(String caller, String node) {
        heartbeat(caller, node).statusCode(200);
        assertEquals(List.of(node), online(node));
    }

    private void assertRefused(String caller, String node, String resource) {
        heartbeat(caller, node).statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString(HEARTBEAT + " on resource: " + resource));
        assertEquals(List.of(), online(node));
    }

    private ValidatableResponse heartbeat(String caller, String node) {
        return SsmRequests.heartbeat(given().port(endpoint.getPort()).header("Authorization", auth(caller, "ssm")), node,
                Map.of());
    }

    private List<String> online(String node) {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, REGION, endpoint)) {
            return ssm.describeInstanceInformationPaginator(r -> { }).instanceInformationList().stream()
                    .map(InstanceInformation::instanceId).filter(node::equals).toList();
        }
    }

    private String user(String statements) {
        String name = uniqueName("agent");
        String authorization = auth(ACCOUNT, "iam");
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policyOf(statements));
        return key;
    }

    private static String node(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
    }
}
