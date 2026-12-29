package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Agents that call an API as the instance they run on. Each has the credentials that IMDS issues to its instance and
 * signs with the SDK's signer. Global signature validation is off in the profiles these tests use.
 */
abstract class InstanceAgentFixture {
    static final String INSTANCE_IDENTITY =
            "/latest/meta-data/identity-credentials/ec2/security-credentials/ec2-instance";

    @TestHTTPResource("/")
    URI endpoint;
    @Inject
    IamService iam;
    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    abstract String account();

    /** {@code arn} is the instance's own. */
    record Agent(IamClient client, String role, String roleArn, String region, Instance instance,
                 Ec2MetadataTestFixture metadata, AwsSessionCredentials credentials, String arn) {
        String id() {
            return instance.getInstanceId();
        }
    }

    /** An agent on an instance whose role nothing is allowed to yet. The account may assume that role as well. */
    Agent agent(String region) throws Exception {
        String name = "agent-" + UUID.randomUUID();
        IamClient client = IamClient.builder().endpointOverride(endpoint).region(Region.of(region))
                .credentialsProvider(root()).build();
        cleanup.register(client::close);
        String root = AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), "iam", account(), "root").toString();
        String roleArn = client.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"ec2.amazonaws.com","AWS":"%s"},"Action":"sts:AssumeRole"}]}
                """.formatted(root))).role().arn();
        cleanup.register(() -> client.deleteRole(request -> request.roleName(name)));
        String profileArn = client.createInstanceProfile(request -> request.instanceProfileName(name))
                .instanceProfile().arn();
        cleanup.register(() -> client.deleteInstanceProfile(request -> request.instanceProfileName(name)));
        client.addRoleToInstanceProfile(request -> request.instanceProfileName(name).roleName(name));
        cleanup.register(() -> client.removeRoleFromInstanceProfile(
                request -> request.instanceProfileName(name).roleName(name)));
        Instance instance = new Instance();
        instance.setInstanceId(newId("i-"));
        instance.setRegion(region);
        instance.setOwnerId(account());
        instance.setIamInstanceProfileArn(profileArn);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(account());
        when(config.defaultRegion()).thenReturn(region);
        Ec2MetadataTestFixture metadata = new Ec2MetadataTestFixture();
        cleanup.register(() -> {
            try {
                metadata.close();
            } catch (Exception failure) {
                throw new IllegalStateException("Could not retire the test metadata server", failure);
            }
        });
        metadata.start(iam, config, instance);
        return new Agent(client, name, roleArn, region, instance, metadata,
                issued(metadata, "/latest/meta-data/iam/security-credentials/" + name),
                AwsArnUtils.Arn.of("ec2", region, account(), "instance/" + instance.getInstanceId()).toString());
    }

    /** The credentials that IMDS answers for {@code path}. */
    AwsSessionCredentials issued(Ec2MetadataTestFixture metadata, String path) throws Exception {
        HttpResponse<String> token = metadata.putToken("60");
        assertEquals(200, token.statusCode());
        HttpResponse<String> response = metadata.get(path, token.body());
        assertEquals(200, response.statusCode());
        JsonNode document = mapper.readTree(response.body());
        return AwsSessionCredentials.create(document.path("AccessKeyId").asString(),
                document.path("SecretAccessKey").asString(), document.path("Token").asString());
    }

    /** Adds a policy of {@code statements} to the role of the agent's instance. */
    void allow(Agent agent, String statements) {
        String name = "agent-" + UUID.randomUUID();
        agent.client().putRolePolicy(request -> request.roleName(agent.role()).policyName(name)
                .policyDocument(policy(statements)));
        cleanup.register(() -> agent.client().deleteRolePolicy(
                request -> request.roleName(agent.role()).policyName(name)));
    }

    /** The access key of a user of the agent's account with a policy of {@code statements}. */
    AwsBasicCredentials user(Agent agent, String statements) {
        IamClient client = agent.client();
        String user = "agent-" + UUID.randomUUID();
        client.createUser(request -> request.userName(user));
        cleanup.register(() -> client.deleteUser(request -> request.userName(user)));
        client.putUserPolicy(request -> request.userName(user).policyName("agent").policyDocument(policy(statements)));
        cleanup.register(() -> client.deleteUserPolicy(request -> request.userName(user).policyName("agent")));
        AccessKey key = client.createAccessKey(request -> request.userName(user)).accessKey();
        cleanup.register(() -> client.deleteAccessKey(request -> request.userName(user)
                .accessKeyId(key.accessKeyId())));
        return AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey());
    }

    static String statement(String effect, String action, String resource) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    StaticCredentialsProvider root() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(account(), "test"));
    }

    static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
    }

    /** What the JSON operation {@code target} answers a request that {@code credentials} signed at {@code clock}. */
    HttpResponse<String> signed(AwsCredentials credentials, String region, String service, String target,
                                Map<String, ?> input, Clock clock) throws Exception {
        return signed(credentials, region, service, clock, SdkHttpFullRequest.builder().uri(endpoint)
                        .putHeader("Content-Type", "application/x-amz-json-1.1").putHeader("X-Amz-Target", target),
                mapper.writeValueAsBytes(input), HttpResponse.BodyHandlers.ofString());
    }

    static <T> HttpResponse<T> signed(AwsCredentials credentials, String region, String service, Clock clock,
                                      SdkHttpFullRequest.Builder request, byte[] body,
                                      HttpResponse.BodyHandler<T> handler) throws Exception {
        SdkHttpFullRequest signed = Aws4Signer.create().sign(request.method(SdkHttpMethod.POST)
                .contentStreamProvider(() -> new ByteArrayInputStream(body)).build(), Aws4SignerParams.builder()
                .awsCredentials(credentials).signingName(service).signingRegion(Region.of(region))
                .signingClockOverride(clock).build());
        HttpRequest.Builder http = HttpRequest.newBuilder(signed.getUri()).timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        signed.headers().forEach((name, values) -> {
            if (!"host".equalsIgnoreCase(name) && !"content-length".equalsIgnoreCase(name)) {
                values.forEach(value -> http.header(name, value));
            }
        });
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(http.build(), handler);
        }
    }

    static void assertStatus(int expected, HttpResponse<String> response) {
        assertEquals(expected, response.statusCode(), response.body());
        if (expected >= 400) {
            assertTrue(response.body().contains("Exception"), response.body());
        }
    }
}
