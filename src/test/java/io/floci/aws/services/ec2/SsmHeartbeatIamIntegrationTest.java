package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.auth.signer.Aws4Signer;
import software.amazon.awssdk.auth.signer.params.Aws4SignerParams;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.InstanceInformationStringFilter;
import software.amazon.awssdk.services.ssm.model.PingStatus;
import software.amazon.awssdk.services.ssm.model.SsmException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * UpdateInstanceInformation, the SSM Agent's heartbeat, reports a node online. It is checked on the node it names,
 * the EC2 instance of an {@code i-} id, and an EC2 instance is reported only by that instance's own IMDS session.
 * Uses real IMDS issuance and the SDK signer, with global signature validation disabled.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmHeartbeatIamIntegrationTest {
    private static final String ACCOUNT = "246813579012";
    private static final String REGION = "us-east-1";
    private static final String HEARTBEAT = "ssm:UpdateInstanceInformation";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;
    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnTheInstancesArnRefusesItsHeartbeat() throws Exception {
        Agent agent = agent();
        allow(agent, "{\"Effect\":\"Allow\",\"Action\":\"" + HEARTBEAT + "\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"" + HEARTBEAT + "\",\"Resource\":\"" + agent.arn() + "\"}");
        assertRefused(heartbeat(agent.credentials(), agent.instanceId()));
        assertNotOnline(agent.instanceId());
    }

    @Test
    void anInstanceCannotReportAnotherInstanceOnline() throws Exception {
        Agent agent = agent();
        allow(agent, "{\"Effect\":\"Allow\",\"Action\":\"" + HEARTBEAT + "\",\"Resource\":\"*\"}");
        String other = instanceId();
        assertRefused(heartbeat(agent.credentials(), other));
        assertNotOnline(other);
    }

    @Test
    void aCallerThatIsNoInstanceCannotReportOneOnline() throws Exception {
        Agent agent = agent();
        AwsBasicCredentials user = user(agent, "{\"Effect\":\"Allow\",\"Action\":\"" + HEARTBEAT
                + "\",\"Resource\":\"*\"}");
        assertRefused(heartbeat(user, agent.instanceId()));
        assertNotOnline(agent.instanceId());
    }

    @Test
    void theInstancesOwnSessionReportsItOnline() throws Exception {
        Agent agent = agent();
        allow(agent, "{\"Effect\":\"Allow\",\"Action\":\"" + HEARTBEAT + "\",\"Resource\":\"" + agent.arn() + "\"}");
        HttpResponse<String> response = heartbeat(agent.credentials(), agent.instanceId());
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(List.of(PingStatus.ONLINE), information(agent.instanceId()).stream()
                .map(InstanceInformation::pingStatus).toList());
    }

    /**
     * A managed node's heartbeat is checked on the node's own ARN: Floci issues no managed-node credentials, so that
     * check is IAM's alone. A Deny on one node refuses its heartbeat, and another node's goes through.
     */
    @Test
    void aDenyOnAManagedNodesArnRefusesItsHeartbeat() throws Exception {
        Agent agent = agent();
        String denied = "mi-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        String other = "mi-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        AwsBasicCredentials user = user(agent, "{\"Effect\":\"Allow\",\"Action\":\"" + HEARTBEAT
                + "\",\"Resource\":\"*\"},{\"Effect\":\"Deny\",\"Action\":\"" + HEARTBEAT + "\",\"Resource\":\""
                + AwsArnUtils.Arn.of("ssm", REGION, ACCOUNT, "managed-instance/" + denied) + "\"}");
        assertRefused(heartbeat(user, denied));
        assertNotOnline(denied);
        HttpResponse<String> response = heartbeat(user, other);
        assertEquals(200, response.statusCode(), response.body());
    }

    @Test
    void aHeartbeatNamingNoNodeIsRefused() throws Exception {
        Agent agent = agent();
        allow(agent, "{\"Effect\":\"Allow\",\"Action\":\"" + HEARTBEAT + "\",\"Resource\":\"*\"}");
        HttpResponse<String> response = heartbeat(agent.credentials(), "");
        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().contains("ValidationException"), response.body());
    }

    /** The instance's own key signed with another secret is refused, with global signature validation off. */
    @Test
    void theInstancesKeyWithAWrongSignatureIsRefused() throws Exception {
        Agent agent = agent();
        allow(agent, "{\"Effect\":\"Allow\",\"Action\":\"" + HEARTBEAT + "\",\"Resource\":\"*\"}");
        AwsSessionCredentials forged = AwsSessionCredentials.create(agent.credentials().accessKeyId(),
                "wrong-secret", agent.credentials().sessionToken());
        HttpResponse<String> response = heartbeat(forged, agent.instanceId());
        assertEquals(403, response.statusCode(), response.body());
        assertNotOnline(agent.instanceId());
    }

    /** An IAM user of the account with {@code statements} as its policy. */
    private AwsBasicCredentials user(Agent agent, String statements) {
        String user = "heartbeat-" + UUID.randomUUID();
        agent.client().createUser(request -> request.userName(user));
        cleanup.register(() -> agent.client().deleteUser(request -> request.userName(user)));
        agent.client().putUserPolicy(request -> request.userName(user).policyName("heartbeat")
                .policyDocument(policy(statements)));
        cleanup.register(() -> agent.client().deleteUserPolicy(request -> request.userName(user)
                .policyName("heartbeat")));
        AccessKey key = agent.client().createAccessKey(request -> request.userName(user)).accessKey();
        cleanup.register(() -> agent.client().deleteAccessKey(request -> request.userName(user)
                .accessKeyId(key.accessKeyId())));
        return AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey());
    }

    private Agent agent() throws Exception {
        String name = "heartbeat-agent-" + UUID.randomUUID();
        IamClient client = IamClient.builder().endpointOverride(endpoint).region(Region.of(REGION))
                .credentialsProvider(root()).build();
        cleanup.register(client::close);
        client.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                """));
        cleanup.register(() -> client.deleteRole(request -> request.roleName(name)));
        String profileArn = client.createInstanceProfile(request -> request.instanceProfileName(name))
                .instanceProfile().arn();
        cleanup.register(() -> client.deleteInstanceProfile(request -> request.instanceProfileName(name)));
        client.addRoleToInstanceProfile(request -> request.instanceProfileName(name).roleName(name));
        cleanup.register(() -> client.removeRoleFromInstanceProfile(
                request -> request.instanceProfileName(name).roleName(name)));
        Instance instance = new Instance();
        instance.setInstanceId(instanceId());
        instance.setRegion(REGION);
        instance.setOwnerId(ACCOUNT);
        instance.setIamInstanceProfileArn(profileArn);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.defaultRegion()).thenReturn(REGION);
        Ec2MetadataTestFixture metadata = new Ec2MetadataTestFixture();
        cleanup.register(() -> {
            try {
                metadata.close();
            } catch (Exception failure) {
                throw new IllegalStateException("Could not retire the test metadata server", failure);
            }
        });
        metadata.start(iam, config, instance);
        HttpResponse<String> token = metadata.putToken("60");
        assertEquals(200, token.statusCode());
        HttpResponse<String> issued = metadata.get("/latest/meta-data/iam/security-credentials/" + name, token.body());
        assertEquals(200, issued.statusCode());
        JsonNode document = mapper.readTree(issued.body());
        AwsSessionCredentials credentials = AwsSessionCredentials.create(document.path("AccessKeyId").asString(),
                document.path("SecretAccessKey").asString(), document.path("Token").asString());
        return new Agent(client, name, instance.getInstanceId(), credentials);
    }

    private void allow(Agent agent, String statements) {
        agent.client().putRolePolicy(request -> request.roleName(agent.role()).policyName("heartbeat")
                .policyDocument(policy(statements)));
        cleanup.register(() -> agent.client().deleteRolePolicy(
                request -> request.roleName(agent.role()).policyName("heartbeat")));
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    private HttpResponse<String> heartbeat(AwsCredentials credentials, String instanceId) throws Exception {
        byte[] body = mapper.writeValueAsBytes(Map.of("InstanceId", instanceId, "AgentName", "amazon-ssm-agent",
                "AgentVersion", "3.3.5700.0", "PlatformType", "Linux"));
        SdkHttpFullRequest request = SdkHttpFullRequest.builder().method(SdkHttpMethod.POST).uri(endpoint)
                .putHeader("Content-Type", "application/x-amz-json-1.1")
                .putHeader("X-Amz-Target", "AmazonSSM.UpdateInstanceInformation")
                .contentStreamProvider(() -> new ByteArrayInputStream(body)).build();
        SdkHttpFullRequest signed = Aws4Signer.create().sign(request, Aws4SignerParams.builder()
                .awsCredentials(credentials).signingName("ssm").signingRegion(Region.of(REGION)).build());
        HttpRequest.Builder http = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        signed.headers().forEach((name, values) -> {
            if (!"host".equalsIgnoreCase(name) && !"content-length".equalsIgnoreCase(name)) {
                values.forEach(value -> http.header(name, value));
            }
        });
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(http.build(), HttpResponse.BodyHandlers.ofString());
        }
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

    private static String instanceId() {
        return "i-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
    }

    private static StaticCredentialsProvider root() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT, "test"));
    }

    private record Agent(IamClient client, String role, String instanceId, AwsSessionCredentials credentials) {
        String arn() {
            return AwsArnUtils.Arn.of("ec2", REGION, ACCOUNT, "instance/" + instanceId).toString();
        }
    }
}
