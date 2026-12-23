package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.codedeploy.CodeDeployAgentCommands;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The secure CodeDeploy agent endpoint ({@code codedeploy-commands-secure}, the agent's {@code enable_auth_policy}
 * mode) under IAM enforcement: wire compatibility, the IAM decision on its own actions, and the binding of each call to
 * the instance whose instance-profile credential signed it. Uses real IMDS issuance and the SDK signer, with global
 * signature validation disabled. Agent execution is covered separately.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeDeploySecureAgentIntegrationTest {
    private static final String ACCOUNT = "444444444444";
    private static final String REGION = "us-east-1";
    private static final String SECURE = "codedeploy-commands-secure";
    private static final String SECURE_TARGET = "CodeDeployCommandService.";
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;
    @Inject
    CodeDeployAgentCommands commands;
    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theSecureAgentCanFetchASignedSpecificationAcknowledgeAndCompleteItsCommand() throws Exception {
        Agent agent = agent();
        allow(agent, SECURE + ":*");
        Work work = work(agent.host(), "DownloadBundle");

        JsonNode poll = json(200, call(agent, "PollHostCommand", Map.of("HostIdentifier", agent.host())));
        assertEquals("DownloadBundle", poll.at("/HostCommand/CommandName").asString());
        assertEquals(work.deployment(), poll.at("/HostCommand/DeploymentExecutionId").asString());
        String command = poll.at("/HostCommand/HostCommandIdentifier").asString();
        JsonNode specification = json(200, call(agent, "GetDeploymentSpecification",
                Map.of("HostIdentifier", agent.host(), "DeploymentExecutionId", work.deployment())));
        assertEquals("PKCS7/JSON", specification.at("/DeploymentSpecification/GenericEnvelope/Format").asString());
        assertTrue(specification.at("/DeploymentSpecification/GenericEnvelope/Payload").asString()
                .contains("BEGIN PKCS7"));
        assertEquals("InProgress", json(200, call(agent, "PutHostCommandAcknowledgement",
                Map.of("HostCommandIdentifier", command))).path("CommandStatus").asString());
        assertEquals("InProgress", json(200, call(agent, "PostHostCommandUpdate",
                Map.of("HostCommandIdentifier", command))).path("CommandStatus").asString());
        assertFalse(work.ticket().result().toCompletableFuture().isDone());

        Map<String, Object> completion = Map.of("HostCommandIdentifier", command, "CommandStatus", "Succeeded",
                "Diagnostics", Map.of("Format", "JSON", "Payload", "{\"error_code\":0}"));
        assertStatus(200, call(agent, "PutHostCommandComplete", completion));
        assertStatus(200, call(agent, "PutHostCommandComplete", completion));
        assertEquals(new CodeDeployAgentCommands.Result("Succeeded", "{\"error_code\":0}"),
                work.ticket().result().toCompletableFuture().join());
    }

    @Test
    void theRpcFacadeKeepsAgentEnvelopesAsStringsAndCompletionHasNoBody() throws Exception {
        Agent agent = agent();
        allow(agent, SECURE + ":*");
        Work work = work(agent.host(), "Install");

        JsonNode poll = CBOR.readTree(rpc(agent, "PollHostCommand", Map.of("HostIdentifier", agent.host())));
        String command = poll.at("/HostCommand/HostCommandIdentifier").textValue();
        assertEquals("Install", poll.at("/HostCommand/CommandName").textValue());
        JsonNode specification = CBOR.readTree(rpc(agent, "GetDeploymentSpecification",
                Map.of("HostIdentifier", agent.host(), "DeploymentExecutionId", work.deployment())));
        JsonNode envelope = specification.at("/DeploymentSpecification/GenericEnvelope");
        assertEquals("PKCS7/JSON", envelope.path("Format").textValue());
        assertTrue(envelope.path("Payload").isString());
        assertTrue(envelope.path("Payload").textValue().contains("BEGIN PKCS7"));
        assertEquals("InProgress", CBOR.readTree(rpc(agent, "PutHostCommandAcknowledgement",
                Map.of("HostCommandIdentifier", command))).path("CommandStatus").textValue());
        assertEquals("InProgress", CBOR.readTree(rpc(agent, "PostHostCommandUpdate",
                Map.of("HostCommandIdentifier", command, "EstimatedCompletionTime", "2026-02-19T12:00:00Z")))
                .path("CommandStatus").textValue());
        assertEquals(0, rpc(agent, "PutHostCommandComplete",
                Map.of("HostCommandIdentifier", command, "CommandStatus", "Succeeded",
                        "Diagnostics", Map.of("Format", "JSON", "Payload", "{\"error_code\":0}"))).length);
        assertEquals(new CodeDeployAgentCommands.Result("Succeeded", "{\"error_code\":0}"),
                work.ticket().result().toCompletableFuture().join());
    }

    /** IAM allows the secure action on any host, but the endpoint is bound to the signing instance. */
    @ParameterizedTest
    @ValueSource(strings = {"PollHostCommand", "GetDeploymentSpecification",
            "PutHostCommandAcknowledgement", "PostHostCommandUpdate", "PutHostCommandComplete"})
    void aSecureAgentCannotReachAnotherHostsCommands(String action) throws Exception {
        Agent agent = agent();
        allow(agent, SECURE + ":*");
        String other = agent.host() + "0";
        Work work = work(other, "DownloadBundle");
        Map<String, String> request = switch (action) {
            case "PollHostCommand" -> Map.of("HostIdentifier", other);
            case "GetDeploymentSpecification" -> Map.of(
                    "HostIdentifier", other, "DeploymentExecutionId", work.deployment());
            case "PutHostCommandComplete" -> Map.of(
                    "HostCommandIdentifier", work.identifier(), "CommandStatus", "Succeeded");
            default -> Map.of("HostCommandIdentifier", work.identifier());
        };
        if ("PutHostCommandComplete".equals(action)) {
            commands.acknowledge(ACCOUNT, REGION, work.identifier());
        }

        HttpResponse<String> response = call(agent, action, request);

        assertStatus(400, response);
        assertTrue(response.body().contains("AccessDeniedException"), response.body());
        assertFalse(work.ticket().result().toCompletableFuture().isDone());
    }

    /** Whatever IAM allows them, only the instance-profile credential is a host on the secure endpoint. */
    @ParameterizedTest
    @ValueSource(strings = {"iam-user", "named-role-session", "account-root", "instance-identity-role"})
    void onlyTheInstanceProfileCredentialCanUseSecureCommands(String caller) throws Exception {
        Agent agent = agent();
        allow(agent, SECURE + ":*");
        Work work = work(agent.host(), "DownloadBundle");
        AwsCredentials credentials = switch (caller) {
            case "iam-user" -> {
                String user = "secure-agent-" + UUID.randomUUID();
                agent.client().createUser(request -> request.userName(user));
                cleanup.register(() -> agent.client().deleteUser(request -> request.userName(user)));
                agent.client().putUserPolicy(request -> request.userName(user).policyName("agent")
                        .policyDocument(policy(SECURE + ":*")));
                cleanup.register(() -> agent.client().deleteUserPolicy(request -> request.userName(user)
                        .policyName("agent")));
                AccessKey key = agent.client().createAccessKey(request -> request.userName(user)).accessKey();
                cleanup.register(() -> agent.client().deleteAccessKey(request -> request.userName(user)
                        .accessKeyId(key.accessKeyId())));
                yield AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey());
            }
            case "named-role-session" -> {
                try (StsClient sts = StsClient.builder().endpointOverride(endpoint)
                        .region(Region.of(REGION)).credentialsProvider(root()).build()) {
                    Credentials session = sts.assumeRole(request -> request.roleArn(agent.roleArn())
                            .roleSessionName(agent.instance().getInstanceId())).credentials();
                    yield AwsSessionCredentials.create(
                            session.accessKeyId(), session.secretAccessKey(), session.sessionToken());
                }
            }
            case "account-root" -> AwsBasicCredentials.create(ACCOUNT, "test");
            default -> credentials(agent.metadata(), "/latest/meta-data/identity-credentials/ec2/"
                    + "security-credentials/ec2-instance");
        };

        assertStatus(400, signed(credentials, REGION, SECURE, SECURE_TARGET + "PollHostCommand",
                Map.of("HostIdentifier", agent.host()), Clock.systemUTC()));
        assertEquals(work.identifier(), ((Map<?, ?>) commands.poll(ACCOUNT, REGION, agent.host())
                .get("HostCommand")).get("HostCommandIdentifier"));
    }

    /** The instance-profile credential is verified on the secure endpoint, as on the default one. */
    @ParameterizedTest
    @ValueSource(strings = {"wrong-secret", "missing-token", "wrong-token", "expired-signature", "wrong-scope"})
    void secureAuthenticationChecksTheSignatureAndSessionEvenWithoutGlobalValidation(String fault)
            throws Exception {
        Agent agent = agent();
        allow(agent, SECURE + ":*");
        work(agent.host(), "DownloadBundle");
        AwsSessionCredentials issued = agent.credentials();
        AwsCredentials credentials = switch (fault) {
            case "wrong-secret" -> AwsSessionCredentials.create(
                    issued.accessKeyId(), "wrong-secret", issued.sessionToken());
            case "missing-token" -> AwsBasicCredentials.create(issued.accessKeyId(), issued.secretAccessKey());
            case "wrong-token" -> AwsSessionCredentials.create(
                    issued.accessKeyId(), issued.secretAccessKey(), "wrong-token");
            default -> issued;
        };
        Clock clock = "expired-signature".equals(fault)
                ? Clock.fixed(Instant.now().minusSeconds(3600), ZoneOffset.UTC) : Clock.systemUTC();
        String scope = "wrong-scope".equals(fault) ? "sts" : SECURE;

        assertStatus(403, signed(credentials, REGION, scope, SECURE_TARGET + "PollHostCommand",
                Map.of("HostIdentifier", agent.host()), clock));
    }

    @Test
    void publicCodeDeployPermissionsCannotBeUsedForTheAgentApiEvenWithAMisleadingSigningScope() {
        String key = user("codedeploy:*");
        given().header("Authorization", auth(key, REGION, "codedeploy"))
                .header("X-Amz-Target", SECURE_TARGET + "PollHostCommand").contentType("application/x-amz-json-1.1")
                .body(Map.of("HostIdentifier", "host")).post("/").then()
                .statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body(containsString(SECURE + ":PollHostCommand"));
    }

    @Test
    void agentPermissionsDoNotGrantPublicDeploymentManagement() throws Exception {
        Agent agent = agent();
        allow(agent, SECURE + ":*");
        HttpResponse<String> list = signed(agent.credentials(), REGION, SECURE, "CodeDeploy_20141006.ListApplications",
                Map.of(), Clock.systemUTC());
        assertStatus(400, list);
        assertTrue(list.body().contains("AccessDeniedException") && list.body().contains("codedeploy:ListApplications"),
                list.body());
        HttpResponse<String> create = call(agent, "CreateApplication", Map.of("applicationName", "unexpected"));
        assertStatus(400, create);
        assertTrue(create.body().contains("UnknownOperationException"), create.body());
    }

    @Test
    void invalidDiagnosticsCannotAcknowledgeOrCompleteAHostCommand() throws Exception {
        Agent agent = agent();
        allow(agent, SECURE + ":*");
        Work work = work(agent.host(), "Install");
        String command = json(200, call(agent, "PollHostCommand", Map.of("HostIdentifier", agent.host())))
                .at("/HostCommand/HostCommandIdentifier").asString();
        HttpResponse<String> oversized = call(agent, "PutHostCommandAcknowledgement",
                Map.of("HostCommandIdentifier", command, "Diagnostics",
                        Map.of("Format", "JSON", "Payload", "x".repeat(8193))));
        assertStatus(400, oversized);
        assertTrue(oversized.body().contains("ValidationException"), oversized.body());
        assertFalse(work.ticket().accepted().toCompletableFuture().isDone());
        HttpResponse<String> misspelled = call(agent, "PollHostCommand", Map.of("hostIdentifier", agent.host()));
        assertStatus(400, misspelled);
        assertTrue(misspelled.body().contains("ValidationException"), misspelled.body());
        HttpResponse<String> unacknowledged = call(agent, "PutHostCommandComplete",
                Map.of("HostCommandIdentifier", command, "CommandStatus", "Succeeded"));
        assertStatus(400, unacknowledged);
        assertTrue(unacknowledged.body().contains("InvalidHostCommandIdentifierException"), unacknowledged.body());
        assertFalse(work.ticket().result().toCompletableFuture().isDone());
    }

    private Agent agent() throws Exception {
        String name = "secure-agent-" + UUID.randomUUID();
        IamClient client = IamClient.builder().endpointOverride(endpoint).region(Region.of(REGION))
                .credentialsProvider(root()).build();
        cleanup.register(client::close);
        String rootArn = AwsArnUtils.Arn.global(AwsRegions.partitionFor(REGION), "iam", ACCOUNT, "root").toString();
        String roleArn = client.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"ec2.amazonaws.com","AWS":"%s"},"Action":"sts:AssumeRole"}]}
                """.formatted(rootArn))).role().arn();
        cleanup.register(() -> client.deleteRole(request -> request.roleName(name)));
        String profileArn = client.createInstanceProfile(request -> request.instanceProfileName(name))
                .instanceProfile().arn();
        cleanup.register(() -> client.deleteInstanceProfile(request -> request.instanceProfileName(name)));
        client.addRoleToInstanceProfile(request -> request.instanceProfileName(name).roleName(name));
        cleanup.register(() -> client.removeRoleFromInstanceProfile(
                request -> request.instanceProfileName(name).roleName(name)));
        Instance instance = new Instance();
        instance.setInstanceId("i-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17));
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
        AwsSessionCredentials credentials = credentials(metadata, "/latest/meta-data/iam/security-credentials/" + name);
        String host = AwsArnUtils.Arn.of("ec2", REGION, ACCOUNT, "instance/" + instance.getInstanceId()).toString();
        return new Agent(client, name, roleArn, instance, metadata, credentials, host);
    }

    private AwsSessionCredentials credentials(Ec2MetadataTestFixture metadata, String path) throws Exception {
        HttpResponse<String> token = metadata.putToken("60");
        assertEquals(200, token.statusCode());
        HttpResponse<String> response = metadata.get(path, token.body());
        assertEquals(200, response.statusCode());
        JsonNode document = mapper.readTree(response.body());
        return AwsSessionCredentials.create(document.path("AccessKeyId").asString(),
                document.path("SecretAccessKey").asString(), document.path("Token").asString());
    }

    private void allow(Agent agent, String action) {
        String name = "agent-" + UUID.randomUUID();
        agent.client().putRolePolicy(request -> request.roleName(agent.role()).policyName(name)
                .policyDocument(policy(action)));
        cleanup.register(() -> agent.client().deleteRolePolicy(
                request -> request.roleName(agent.role()).policyName(name)));
    }

    private static String policy(String action) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*"}]}
                """.formatted(action);
    }

    private String user(String action) {
        String name = "agent-protocol-" + UUID.randomUUID().toString().substring(0, 8);
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCOUNT, "iam"), name).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), name, "agent",
                policy(action));
        return key;
    }

    private static StaticCredentialsProvider root() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT, "test"));
    }

    private Work work(String host, String name) {
        String deployment = "d-" + UUID.randomUUID();
        CodeDeployAgentCommands.Session session = commands.open(ACCOUNT, REGION, deployment, deployment,
                List.of(host), Map.of("DeploymentId", deployment));
        cleanup.register(() -> commands.close(session));
        CodeDeployAgentCommands.Ticket ticket = commands.enqueue(session, host, name);
        Map<?, ?> command = (Map<?, ?>) commands.poll(ACCOUNT, REGION, host).get("HostCommand");
        return new Work(deployment, (String) command.get("HostCommandIdentifier"), ticket);
    }

    private HttpResponse<String> call(Agent agent, String action, Map<String, ?> request) throws Exception {
        return signed(agent.credentials(), REGION, SECURE, SECURE_TARGET + action, request, Clock.systemUTC());
    }

    private HttpResponse<String> signed(AwsCredentials credentials, String region, String service,
                                        String target, Map<String, ?> input, Clock clock) throws Exception {
        byte[] body = mapper.writeValueAsBytes(input);
        SdkHttpFullRequest request = SdkHttpFullRequest.builder().method(SdkHttpMethod.POST).uri(endpoint)
                .putHeader("Content-Type", "application/x-amz-json-1.1").putHeader("X-Amz-Target", target)
                .contentStreamProvider(() -> new ByteArrayInputStream(body)).build();
        return send(sign(request, credentials, region, service, clock), body, HttpResponse.BodyHandlers.ofString());
    }

    private byte[] rpc(Agent agent, String operation, Map<String, Object> input) throws Exception {
        byte[] body = CBOR.writeValueAsBytes(input);
        SdkHttpFullRequest request = SdkHttpFullRequest.builder().method(SdkHttpMethod.POST)
                .uri(endpoint.resolve("/service/CodeDeployCommandService/operation/" + operation))
                .putHeader("Content-Type", "application/cbor").putHeader("smithy-protocol", "rpc-v2-cbor")
                .contentStreamProvider(() -> new ByteArrayInputStream(body)).build();
        HttpResponse<byte[]> response = send(sign(request, agent.credentials(), REGION, SECURE, Clock.systemUTC()),
                body, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode(), new String(response.body()));
        return response.body();
    }

    private static SdkHttpFullRequest sign(SdkHttpFullRequest request, AwsCredentials credentials, String region,
                                           String service, Clock clock) {
        return Aws4Signer.create().sign(request, Aws4SignerParams.builder()
                .awsCredentials(credentials).signingName(service).signingRegion(Region.of(region))
                .signingClockOverride(clock).build());
    }

    private static <T> HttpResponse<T> send(SdkHttpFullRequest signed, byte[] body,
                                            HttpResponse.BodyHandler<T> handler) throws Exception {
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

    private JsonNode json(int expected, HttpResponse<String> response) throws Exception {
        assertStatus(expected, response);
        return mapper.readTree(response.body());
    }

    private static void assertStatus(int expected, HttpResponse<?> response) {
        assertEquals(expected, response.statusCode(), String.valueOf(response.body()));
    }

    private record Agent(IamClient client, String role, String roleArn, Instance instance,
                         Ec2MetadataTestFixture metadata, AwsSessionCredentials credentials, String host) {}

    private record Work(String deployment, String identifier, CodeDeployAgentCommands.Ticket ticket) {}
}
