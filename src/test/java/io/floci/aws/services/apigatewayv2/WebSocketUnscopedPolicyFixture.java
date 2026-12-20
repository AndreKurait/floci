package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.organizations.OrganizationsClient;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Real IAM, signed connection and native CloudWatch effects for both supported role-authorizer constructors. */
abstract class WebSocketUnscopedPolicyFixture {

    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";
    private static final String ALLOW_METRIC =
            "{\"Effect\":\"Allow\",\"Action\":\"cloudwatch:PutMetricData\",\"Resource\":\"*\"}";
    private static final String ALLOW_CONNECT =
            "{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}";
    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}";

    enum CallAs { CALLER, ROLE }

    enum NamespacePolicy {
        ALLOW_MATCH(true), ALLOW_OTHER(false), DENY_MATCH(false), DENY_OTHER(true),
        BOUNDARY_MATCH(false), BOUNDARY_OTHER(true), SCP_MATCH(false), SCP_OTHER(true);

        private final boolean allowed;

        NamespacePolicy(boolean allowed) {
            this.allowed = allowed;
        }
    }

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    ApiGatewayIntegrationAuthorizer integrationAuthorizer;

    @Inject
    IamService iam;

    @Inject
    OrganizationsService organizations;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    abstract boolean legacyRoleConstructor();

    static Stream<Arguments> scenarios() {
        return Arrays.stream(CallAs.values()).flatMap(actor -> Arrays.stream(NamespacePolicy.values())
                .map(policy -> Arguments.of(actor, policy)));
    }

    @ParameterizedTest
    @MethodSource("scenarios")
    void unscopedBackendConditionsSurviveTheWebSocketTransport(CallAs actor, NamespacePolicy policy)
            throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String namespace = "ws-unscoped-" + suffix;
        String identityDocument = document(ALLOW_CONNECT, identityStatement(policy, namespace));
        SignedIamUsers.User caller = null;
        String credentials;
        String principalName;
        if (actor == CallAs.CALLER) {
            caller = SignedIamUsers.createUser(endpoint, "ws-unscoped-", "metric", identityDocument);
            SignedIamUsers.User owned = caller;
            cleanup.register(() -> closeUser(owned));
            principalName = caller.name();
            credentials = PASSTHROUGH;
        } else {
            principalName = "ws-unscoped-role-" + suffix;
            credentials = createRole(principalName, identityDocument);
            assertEquals(!legacyRoleConstructor(), integrationAuthorizer.evaluatesRegisteredRoleSessions(credentials),
                    "the intended constructor path must be active");
        }
        if (policy == NamespacePolicy.BOUNDARY_MATCH || policy == NamespacePolicy.BOUNDARY_OTHER) {
            attachBoundary(actor, principalName, suffix, document(ALLOW_ALL,
                    condition("Deny", policy == NamespacePolicy.BOUNDARY_MATCH ? namespace : namespace + "-other")));
        }

        if (policy == NamespacePolicy.SCP_MATCH || policy == NamespacePolicy.SCP_OTHER) {
            attachScp(suffix, document(ALLOW_ALL,
                    condition("Deny", policy == NamespacePolicy.SCP_MATCH ? namespace : namespace + "-other")));
        }

        ApiGatewayV2Client api = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(api::close);
        CloudWatchClient metrics = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(metrics::close);
        String apiId = createApi(api, actor, namespace, credentials);
        String reply = invoke(apiId, caller);
        JsonNode response = reply.stripLeading().startsWith("{") ? JacksonConfig.jsonMapper().readTree(reply) : null;
        String message = response != null && response.has("message") ? response.path("message").asString() : null;
        int identities = metrics.listMetrics(request -> request.namespace(namespace).metricName("condition"))
                .metrics().size();
        double sum = metrics.getMetricStatistics(request -> request.namespace(namespace).metricName("condition")
                        .startTime(Instant.now().minusSeconds(3600)).endTime(Instant.now().plusSeconds(3600))
                        .period(60).statistics(Statistic.SUM))
                .datapoints().stream().mapToDouble(point -> point.sum() == null ? 0 : point.sum()).sum();
        assertAll(() -> assertEquals(policy.allowed ? null : "Internal server error", message, reply),
                () -> assertEquals(policy.allowed ? 1 : 0, identities, "stored metric identities"),
                () -> assertEquals(policy.allowed ? 1.0 : 0.0, sum, "stored metric values"));
    }

    private static String identityStatement(NamespacePolicy policy, String namespace) {
        return switch (policy) {
            case ALLOW_MATCH -> condition("Allow", namespace);
            case ALLOW_OTHER -> condition("Allow", namespace + "-other");
            case DENY_MATCH -> ALLOW_METRIC + "," + condition("Deny", namespace);
            case DENY_OTHER -> ALLOW_METRIC + "," + condition("Deny", namespace + "-other");
            case BOUNDARY_MATCH, BOUNDARY_OTHER, SCP_MATCH, SCP_OTHER -> ALLOW_METRIC;
        };
    }

    private static String condition(String effect, String namespace) {
        return """
                {"Effect":"%s","Action":"cloudwatch:PutMetricData","Resource":"*",
                 "Condition":{"StringEquals":{"cloudwatch:namespace":"%s"}}}
                """.formatted(effect, namespace);
    }

    private static String document(String first, String second) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + first + "," + second + "]}";
    }

    private String createRole(String name, String policy) throws Exception {
        String trust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                """;
        String arn = SignedIamUsers.iam(endpoint, "CreateRole", Map.of("RoleName", name,
                        "AssumeRolePolicyDocument", trust)).then().statusCode(200).extract().xmlPath()
                .getString("CreateRoleResponse.CreateRoleResult.Role.Arn");
        cleanup.register(() -> cleanupIam("DeleteRole", Map.of("RoleName", name)));
        SignedIamUsers.iam(endpoint, "PutRolePolicy", Map.of("RoleName", name, "PolicyName", "metric",
                "PolicyDocument", policy)).then().statusCode(200);
        cleanup.register(() -> cleanupIam("DeleteRolePolicy", Map.of("RoleName", name, "PolicyName", "metric")));
        return arn;
    }

    private void attachBoundary(CallAs actor, String name, String suffix, String policy) throws Exception {
        String arn = SignedIamUsers.iam(endpoint, "CreatePolicy", Map.of("PolicyName", "ws-boundary-" + suffix,
                        "PolicyDocument", policy)).then().statusCode(200).extract().xmlPath()
                .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> cleanupIam("DeletePolicy", Map.of("PolicyArn", arn)));
        String kind = actor == CallAs.CALLER ? "User" : "Role";
        SignedIamUsers.iam(endpoint, "Put" + kind + "PermissionsBoundary",
                Map.of(kind + "Name", name, "PermissionsBoundary", arn)).then().statusCode(200);
        cleanup.register(() -> cleanupIam("Delete" + kind + "PermissionsBoundary", Map.of(kind + "Name", name)));
    }

    private void attachScp(String suffix, String content) {
        String managementAccount = Long.toString(600_000_000_000L + Long.parseLong(suffix, 16));
        AccessKey key = SignedIamUsers.createUser(iam, cleanup, managementAccount, "ws-scp-admin-" + suffix,
                "organizations", "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + "]}");
        OrganizationsClient management = AwsTestClients.create(OrganizationsClient.builder(), key.getAccessKeyId(),
                key.getSecretAccessKey(), Region.US_EAST_1, endpoint);
        cleanup.register(management::close);
        OrganizationsClient member = AwsTestClients.create(OrganizationsClient.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(member::close);
        management.createOrganization(request -> request.featureSet("ALL"));
        cleanup.register(() -> management.deleteOrganization());
        String root = management.listRoots().roots().getFirst().id();
        management.enablePolicyType(request -> request.rootId(root).policyType("SERVICE_CONTROL_POLICY"));
        String handshake = management.inviteAccountToOrganization(request -> request
                .target(target -> target.id("000000000000").type("ACCOUNT"))).handshake().id();
        member.acceptHandshake(request -> request.handshakeId(handshake));
        cleanup.register(() -> management.removeAccountFromOrganization(request -> request.accountId("000000000000")));
        assertEquals(managementAccount, member.describeOrganization().organization().masterAccountId(),
                "the API account must be a member, rather than the exempt management account");
        String policy = management.createPolicy(request -> request.name("ws-scp-" + suffix)
                .description("WebSocket native condition context").type("SERVICE_CONTROL_POLICY")
                .content(content)).policy().policySummary().id();
        cleanup.register(() -> management.deletePolicy(request -> request.policyId(policy)));
        management.attachPolicy(request -> request.policyId(policy).targetId("000000000000"));
        cleanup.register(() -> management.detachPolicy(request -> request.policyId(policy).targetId("000000000000")));
        assertNotNull(organizations.effectiveScpLevels("000000000000"), "native SCP enforcement must be active");
    }

    private String createApi(ApiGatewayV2Client api, CallAs actor, String namespace, String credentials) {
        String apiId = api.createApi(request -> request.name(namespace).protocolType("WEBSOCKET")
                .routeSelectionExpression("$request.body.action")).apiId();
        cleanup.register(() -> api.deleteApi(request -> request.apiId(apiId)));
        api.createRoute(request -> request.apiId(apiId).routeKey("$connect")
                .authorizationType(actor == CallAs.CALLER ? "AWS_IAM" : "NONE"));
        String body = "{\"Namespace\":\"" + namespace
                + "\",\"MetricData\":[{\"MetricName\":\"condition\",\"Value\":1}]}";
        String integrationId = api.createIntegration(request -> request.apiId(apiId).integrationType("AWS")
                .integrationMethod("POST").integrationUri("arn:aws:apigateway:us-east-1:monitoring:action/PutMetricData")
                .credentialsArn(credentials).templateSelectionExpression("$default")
                .requestTemplates(Map.of("$default", body))).integrationId();
        String routeId = api.createRoute(request -> request.apiId(apiId).routeKey("$default")
                .target("integrations/" + integrationId).routeResponseSelectionExpression("$default")).routeId();
        api.createRouteResponse(request -> request.apiId(apiId).routeId(routeId).routeResponseKey("$default"));
        api.createStage(request -> request.apiId(apiId).stageName("prod").autoDeploy(true));
        return apiId;
    }

    private String invoke(String apiId, SignedIamUsers.User caller) throws Exception {
        WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();
        try (HttpClient client = HttpClient.newHttpClient()) {
            WebSocket.Builder builder = client.newWebSocketBuilder();
            if (caller != null) {
                ExecuteApiRequestSigner.signedHeaders("GET", "/ws/" + apiId + "/prod", Map.of(),
                        endpoint.getHost() + ":" + endpoint.getPort(), new byte[0], caller.accessKeyId(),
                        caller.secretAccessKey(), "us-east-1", Instant.now()).forEach(builder::header);
            }
            WebSocket socket = builder.buildAsync(URI.create(WebSocketTestSupport.buildWsUrl(endpoint, apiId, "prod")),
                    capture).get(10, TimeUnit.SECONDS);
            try {
                socket.sendText("{\"action\":\"metric\"}", true).get(5, TimeUnit.SECONDS);
                String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
                assertNotNull(reply, "no reply on the WebSocket connection");
                return reply;
            } finally {
                socket.abort();
            }
        }
    }

    private void closeUser(SignedIamUsers.User user) {
        try {
            user.close();
        } catch (Exception failure) {
            throw new AssertionError("Cannot remove the owned IAM user", failure);
        }
    }

    private void cleanupIam(String action, Map<String, String> parameters) {
        try {
            SignedIamUsers.iam(endpoint, action, parameters).then().statusCode(200);
        } catch (Exception failure) {
            throw new AssertionError("IAM cleanup failed for " + action, failure);
        }
    }
}
