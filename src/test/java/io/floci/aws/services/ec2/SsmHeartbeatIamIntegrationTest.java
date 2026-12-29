package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.InstanceInformationStringFilter;
import software.amazon.awssdk.services.ssm.model.PingStatus;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UpdateInstanceInformation, the SSM Agent's heartbeat, reports a node online. It is checked on the node it names,
 * the EC2 instance of an {@code i-} id, and an EC2 instance is reported only by that instance's own IMDS session.
 * Uses real IMDS issuance and the SDK signer, with global signature validation disabled.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmHeartbeatIamIntegrationTest extends InstanceAgentFixture {
    private static final String ACCOUNT = "246813579012";
    private static final String REGION = "us-east-1";
    private static final String HEARTBEAT = "ssm:UpdateInstanceInformation";
    private static final String ALLOWED = statement("Allow", HEARTBEAT, "*");

    @Override
    String account() {
        return ACCOUNT;
    }

    @Test
    void aDenyOnTheInstancesArnRefusesItsHeartbeat() throws Exception {
        Agent agent = agent(REGION);
        allow(agent, ALLOWED + "," + statement("Deny", HEARTBEAT, agent.arn()));
        assertRefused(heartbeat(agent.credentials(), agent.id()));
        assertNotOnline(agent.id());
    }

    @Test
    void anInstanceCannotReportAnotherInstanceOnline() throws Exception {
        Agent agent = agent(REGION);
        allow(agent, ALLOWED);
        String other = newId("i-");
        assertRefused(heartbeat(agent.credentials(), other));
        assertNotOnline(other);
    }

    @Test
    void aCallerThatIsNoInstanceCannotReportOneOnline() throws Exception {
        Agent agent = agent(REGION);
        AwsBasicCredentials user = user(agent, ALLOWED);
        assertRefused(heartbeat(user, agent.id()));
        assertNotOnline(agent.id());
    }

    @Test
    void theInstancesOwnSessionReportsItOnline() throws Exception {
        Agent agent = agent(REGION);
        allow(agent, statement("Allow", HEARTBEAT, agent.arn()));
        HttpResponse<String> response = heartbeat(agent.credentials(), agent.id());
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of(PingStatus.ONLINE), information(agent.id()).stream()
                .map(InstanceInformation::pingStatus).toList());
    }

    /**
     * A managed node's heartbeat is checked on the node's own ARN: Floci issues no managed-node credentials, so that
     * check is IAM's alone. A Deny on one node refuses its heartbeat, and another node's goes through.
     */
    @Test
    void aDenyOnAManagedNodesArnRefusesItsHeartbeat() throws Exception {
        Agent agent = agent(REGION);
        String denied = newId("mi-");
        String other = newId("mi-");
        AwsBasicCredentials user = user(agent, ALLOWED + "," + statement("Deny", HEARTBEAT,
                AwsArnUtils.Arn.of("ssm", REGION, ACCOUNT, "managed-instance/" + denied).toString()));
        assertRefused(heartbeat(user, denied));
        assertNotOnline(denied);
        HttpResponse<String> response = heartbeat(user, other);
        assertEquals(200, response.statusCode(), response.body());
    }

    @Test
    void aHeartbeatNamingNoNodeIsRefused() throws Exception {
        Agent agent = agent(REGION);
        allow(agent, ALLOWED);
        HttpResponse<String> response = heartbeat(agent.credentials(), "");
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("ValidationException"), response.body());
    }

    /** The instance's own key signed with another secret is refused, with global signature validation off. */
    @Test
    void theInstancesKeyWithAWrongSignatureIsRefused() throws Exception {
        Agent agent = agent(REGION);
        allow(agent, ALLOWED);
        AwsSessionCredentials forged = AwsSessionCredentials.create(agent.credentials().accessKeyId(),
                "wrong-secret", agent.credentials().sessionToken());
        HttpResponse<String> response = heartbeat(forged, agent.id());
        assertEquals(403, response.statusCode(), response.body());
        assertNotOnline(agent.id());
    }

    private HttpResponse<String> heartbeat(AwsCredentials credentials, String instanceId) throws Exception {
        return signed(credentials, REGION, "ssm", "AmazonSSM.UpdateInstanceInformation",
                Map.of("InstanceId", instanceId, "AgentName", "amazon-ssm-agent",
                        "AgentVersion", "3.3.5700.0", "PlatformType", "Linux"), Clock.systemUTC());
    }

    /** What SSM holds for the node, none where it holds no record of it (InvalidInstanceId). */
    private List<InstanceInformation> information(String instanceId) {
        try (SsmClient ssm = SsmClient.builder().endpointOverride(endpoint).region(Region.of(REGION))
                .credentialsProvider(root()).build()) {
            return ssm.describeInstanceInformation(request -> request.filters(InstanceInformationStringFilter
                    .builder().key("InstanceIds").values(instanceId).build())).instanceInformationList();
        } catch (SsmException unknown) {
            assertEquals("InvalidInstanceId", unknown.awsErrorDetails().errorCode(), unknown.getMessage());
            return List.of();
        }
    }

    private void assertNotOnline(String instanceId) {
        assertTrue(information(instanceId).isEmpty(), "a refused heartbeat reports nothing");
    }

    private static void assertRefused(HttpResponse<String> response) {
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("AccessDenied"), response.body());
    }
}
