package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ApiLambdaCallerScenarios;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PublishedFunction;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/** Who may have a WebSocket API's integration invoke its function, when it connects and with every message after. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketIntegrationPermissionIntegrationTest extends ApiLambdaCallerScenarios {

    private static final String OWNER = "000000000000";

    @InjectSpy
    CallerCallAuthorizer callerAuthorizer;

    WebSocketIntegrationPermissionIntegrationTest() {
        super(OWNER, 101, 1);
    }

    @ParameterizedTest
    @CsvSource({"000000000000,us-east-1,AWS_PROXY", "343434343434,us-west-2,AWS_PROXY",
            "000000000000,us-east-1,AWS", "343434343434,us-west-2,AWS"})
    void handshakeRequiresQualifiedGrantAndRechecksAfterRevocation(String targetOwner, String targetRegion,
                                                                  String type) throws Exception {
        grantDecides(api(targetOwner, targetRegion, type, null, "$connect"), List.of());
    }

    @ParameterizedTest
    @CsvSource({"000000000000,us-east-1,AWS_PROXY", "343434343434,eu-west-1,AWS_PROXY",
            "000000000000,us-east-1,AWS", "343434343434,eu-west-1,AWS"})
    void configuredRoleRequiresTrustIdentityAndQualifiedResource(String targetOwner, String targetRegion, String type)
            throws Exception {
        roleDecides(role -> api(targetOwner, targetRegion, type, role, "$connect"));
    }

    @ParameterizedTest
    @CsvSource({"AWS_PROXY,000000000000,000000000000,us-east-1", "AWS,565656565656,343434343434,eu-west-1"})
    void verifiedCallerPoliciesControlQualifiedLambda(String type, String callerAccount, String targetOwner,
                                                      String targetRegion) throws Exception {
        userDecides(callerAccount, api(targetOwner, targetRegion, type, CALLER, "$connect"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void issuedSessionTokenAndSessionPolicyRemainEffective(String type) throws Exception {
        sessionDecides(api(OWNER, REGION, type, CALLER, "$connect"));
    }

    @Test
    void retainedHandshakeIdentityRechecksMessageAndDisconnectAfterRevocation() throws Exception {
        Target target = api(OWNER, REGION, "AWS_PROXY", CALLER, "$connect", "$default", "$disconnect");
        SignedSession key = createUser(OWNER);
        putUserPolicy(OWNER, allows(target));
        BlockingQueue<String> invoked = new LinkedBlockingQueue<>();
        BlockingQueue<Decision> checked = new LinkedBlockingQueue<>();
        doAnswer(call -> {
            Decision decision = (Decision) call.callRealMethod();
            checked.add(decision);
            return decision;
        }).when(callerAuthorizer).authorizeWithResourceKeys(eq(key.accessKeyId()), eq(OWNER), any(), any(), 
                eq(target.function().arn()), any(), any());
        doAnswer(call -> {
            invoked.add(JacksonConfig.jsonMapper().readTree((byte[]) call.getArgument(2)).path("requestContext")
                    .path("eventType").asString());
            return new InvokeResult(200, null, "{\"statusCode\":200}".getBytes(StandardCharsets.UTF_8), null,
                    "lifetime");
        }).when(lambda).invokeTarget(eq(REGION), eq(target.function().arn()), any(byte[].class),
                eq(InvocationType.RequestResponse));
        try (HttpClient client = HttpClient.newHttpClient()) {
            WebSocket.Builder builder = client.newWebSocketBuilder();
            signedHeaders(target, key, Map.of()).forEach(builder::header);
            WebSocket socket = builder.buildAsync(URI.create(url(target)), new WebSocket.Listener() {})
                    .get(10, TimeUnit.SECONDS);
            try {
                assertEquals(Decision.ALLOW, checked.poll(10, TimeUnit.SECONDS));
                assertEquals("CONNECT", invoked.poll(10, TimeUnit.SECONDS));
                socket.sendText("hello", true).get(10, TimeUnit.SECONDS);
                assertEquals(Decision.ALLOW, checked.poll(10, TimeUnit.SECONDS));
                assertEquals("MESSAGE", invoked.poll(10, TimeUnit.SECONDS));
                putUserPolicy(OWNER, denies(target));
                socket.sendText("revoked", true).get(10, TimeUnit.SECONDS);
                assertEquals(Decision.DENY, checked.poll(10, TimeUnit.SECONDS));
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
                assertEquals(Decision.DENY, checked.poll(10, TimeUnit.SECONDS));
                verifyInvocations(target, 2);
            } finally {
                socket.abort();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"allow-userid,AWS_PROXY", "deny-userid,AWS", "allow-token,AWS", "deny-token,AWS_PROXY",
            "allow-tag,AWS_PROXY", "deny-tag,AWS"})
    void configuredRoleUsesRegisteredSessionMetadataAndRevokesIt(String scenario, String type) throws Exception {
        sessionMetadataDecides(scenario, 1, role -> api(OWNER, REGION, type, role, "$connect"));
    }

    private Target api(String targetOwner, String targetRegion, String type, String credentials, String... routes) {
        ApiGatewayV2Client gateway = AwsTestClients.create(ApiGatewayV2Client.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(gateway::close);
        PublishedFunction function = function(targetOwner, targetRegion);
        String api = gateway.createApi(request -> request.name(function.name()).protocolType("WEBSOCKET")
                .routeSelectionExpression("$request.body.action")).apiId();
        cleanup.register(() -> gateway.deleteApi(request -> request.apiId(api)));
        String integration = gateway.createIntegration(request -> request.apiId(api).integrationType(type)
                .integrationMethod("POST").credentialsArn(credentials).integrationUri(function.invocationUri()))
                .integrationId();
        for (String route : routes) {
            gateway.createRoute(request -> request.apiId(api).routeKey(route).authorizationType("NONE")
                    .target("integrations/" + integration));
        }
        gateway.createStage(request -> request.apiId(api).stageName("prod").autoDeploy(true));
        answers(function, BACKEND_ANSWER);
        return new Target(function, api, "prod/$connect");
    }

    private String url(Target target) {
        return WebSocketTestSupport.buildWsUrl(baseUri, target.apiId(), "prod");
    }

    @Override
    protected void invoke(Target target, int status) throws Exception {
        assertEquals(status,
                WebSocketTestSupport.handshakeStatus(url(target), Map.of("Authorization", "identity")));
    }

    @Override
    protected void signedInvoke(Target target, SignedSession key, int status) throws Exception {
        assertEquals(status, WebSocketTestSupport.handshakeStatus(url(target) + "?tag=a%20b",
                signedHeaders(target, key, Map.of("tag", "a b"))));
    }

    private Map<String, String> signedHeaders(Target target, SignedSession key, Map<String, String> query)
            throws Exception {
        Map<String, String> headers = new HashMap<>(ExecuteApiRequestSigner.signedHeaders("GET",
                "/ws/" + target.apiId() + "/prod", query, baseUri.getHost() + ":" + baseUri.getPort(), new byte[0],
                key.accessKeyId(), key.secretAccessKey(), REGION, Instant.now()));
        if (key.sessionToken() != null) {
            headers.put("X-Amz-Security-Token", key.sessionToken());
        }
        return headers;
    }
}
