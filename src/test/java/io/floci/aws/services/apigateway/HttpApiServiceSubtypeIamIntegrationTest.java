package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.CreateIntegrationResponse;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.both;
import static io.floci.aws.testing.IamTestPolicies.trustService;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An HTTP API integration of an AWS service subtype makes its call as the integration's credentials role, or, without
 * one, as the service's principal under the target's resource policy, as a REST integration does. A route under AWS_IAM
 * with caller passthrough makes it as the verified caller.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class HttpApiServiceSubtypeIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String FOREIGN = "444455556666";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";

    @Inject
    SqsService sqs;

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final ApiGatewayV2Client api = account.client(ApiGatewayV2Client.builder());

    @Test
    void sqsSendMessageIsRefusedWhenTheRoleMayNotSend() throws Exception {
        String queue = "sqs-role-denied-" + suffix();
        String queueUrl = createQueue(account.id(), queue);
        String role = role("sqs:ReceiveMessage", queueArn(account.id(), queue));
        String apiId = api("AWS_PROXY", "SQS-SendMessage", role, "NONE", sendParameters(queueUrl));

        Response response = invoke(apiId, "{\"msg\":\"denied\"}");

        assertEquals(403, response.statusCode(), response.asString());
        assertEquals("AccessDenied", response.jsonPath().getString("Error.Code"), response.asString());
        assertEquals(0L, messages(account.id(), queue));
    }

    @Test
    void sqsSendMessageIsSentWhenTheRoleMaySend() throws Exception {
        String queue = "sqs-role-allowed-" + suffix();
        String queueUrl = createQueue(account.id(), queue);
        String role = role("sqs:SendMessage", queueArn(account.id(), queue));
        String apiId = api("AWS_PROXY", "SQS-SendMessage", role, "NONE", sendParameters(queueUrl));

        Response response = invoke(apiId, "{\"msg\":\"allowed\"}");

        assertEquals(200, response.statusCode(), response.asString());
        assertEquals(1L, messages(account.id(), queue));
    }

    @Test
    void sqsSendMessageWithoutARoleToAnotherAccountsQueueWithoutAPolicyIsRefused() throws Exception {
        String queue = "sqs-foreign-denied-" + suffix();
        String queueUrl = createQueue(FOREIGN, queue);
        String apiId = api("AWS_PROXY", "SQS-SendMessage", null, "NONE", sendParameters(queueUrl));

        Response response = invoke(apiId, "{\"msg\":\"no-policy\"}");

        assertEquals(403, response.statusCode(), response.asString());
        assertEquals(0L, messages(FOREIGN, queue));
    }

    @Test
    void sqsSendMessageWithoutARoleToAQueueWhosePolicyAllowsApiGatewayIsSent() throws Exception {
        String queue = "sqs-foreign-policy-" + suffix();
        String queueUrl = createQueue(FOREIGN, queue);
        String apiId = api("AWS_PROXY", "SQS-SendMessage", null, "NONE", sendParameters(queueUrl));
        allowApiGateway(queue, queueUrl, apiId + "/test/POST/send");

        Response response = invoke(apiId, "{\"msg\":\"policy\"}");

        assertEquals(200, response.statusCode(), response.asString());
        assertEquals(1L, messages(FOREIGN, queue));
    }

    /** The source ARN names the route, not the path of the request: {@code /send} is what every case here requests. */
    @ParameterizedTest
    @CsvSource({
            "$default,     $default,      200",
            "$default,     POST/send,     403",
            "POST /{name}, POST/{name},   200",
            "POST /{name}, POST/send,     403",
            "ANY /{name},  POST/{name},   200",
            "ANY /{name},  ANY/{name},    403"})
    void aQueuePolicyGrantsTheRouteARequestMatched(String routeKey, String granted, int status) throws Exception {
        String queue = "sqs-route-arn-" + suffix();
        String queueUrl = createQueue(FOREIGN, queue);
        String apiId = api("AWS_PROXY", "SQS-SendMessage", null, "NONE", sendParameters(queueUrl), routeKey);
        allowApiGateway(queue, queueUrl, apiId + "/test/" + granted);

        Response response = invoke(apiId, "{\"msg\":\"route\"}");

        assertEquals(status, response.statusCode(), response.asString());
        assertEquals(status == 200 ? 1L : 0L, messages(FOREIGN, queue));
    }

    @Test
    void callerPassthroughUnderIamSendsOnlyWhenTheVerifiedCallerMaySend() throws Exception {
        String queue = "sqs-passthrough-" + suffix();
        String queueUrl = createQueue(account.id(), queue);
        String queueArn = queueArn(account.id(), queue);
        String apiId = api("AWS_PROXY", "SQS-SendMessage", PASSTHROUGH, "AWS_IAM", sendParameters(queueUrl));
        Response denied = signedInvoke(apiId, invokeAnd("sqs:ReceiveMessage", queueArn), "{\"msg\":\"denied\"}");
        assertEquals(403, denied.statusCode(), denied.asString());
        assertEquals(true, denied.asString().contains("sqs:SendMessage"), denied.asString());
        assertEquals(0L, messages(account.id(), queue));

        Response allowed = signedInvoke(apiId, invokeAnd("sqs:SendMessage", queueArn), "{\"msg\":\"allowed\"}");
        assertEquals(200, allowed.statusCode(), allowed.asString());
        assertEquals(1L, messages(account.id(), queue));
    }

    /** Lets API Gateway send to a queue of the other account for the route {@code source} names. */
    private void allowApiGateway(String queue, String queueUrl, String source) {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"apigateway.amazonaws.com\"},\"Action\":\"sqs:SendMessage\","
                + "\"Resource\":\"" + queueArn(FOREIGN, queue) + "\",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\""
                + "arn:aws:execute-api:" + REGION + ":" + account.id() + ":" + source + "\"}}}]}";
        RequestScopes.runAs(FOREIGN, REGION, () -> sqs.setQueueAttributes(queueUrl, Map.of("Policy", policy), REGION));
    }

    private String api(String type, String subtype, String credentials, String authorizationType,
                       Map<String, String> parameters) {
        return api(type, subtype, credentials, authorizationType, parameters, "POST /send");
    }

    private String api(String type, String subtype, String credentials, String authorizationType,
                       Map<String, String> parameters, String routeKey) {
        String apiId = api.createApi(r -> r.name("svc-" + suffix()).protocolType("HTTP")).apiId();
        CreateIntegrationResponse integration = api.createIntegration(r -> r.apiId(apiId).integrationType(type)
                .integrationSubtype(subtype).payloadFormatVersion("1.0").credentialsArn(credentials)
                .requestParameters(parameters));
        api.createRoute(r -> r.apiId(apiId).routeKey(routeKey).authorizationType(authorizationType)
                .target("integrations/" + integration.integrationId()));
        api.createStage(r -> r.apiId(apiId).stageName("test").autoDeploy(true));
        return apiId;
    }

    private static Map<String, String> sendParameters(String queueUrl) {
        return Map.of("QueueUrl", queueUrl, "MessageBody", "$request.body.msg");
    }

    /** The policy of an SQS action on {@code resource} plus execute-api:Invoke, which an AWS_IAM route also needs. */
    private static String invokeAnd(String action, String resource) {
        return both(allow("\"" + action + "\"", resource), allow("\"execute-api:Invoke\"", "*"));
    }

    private String role(String action, String resource) {
        return account.role(trustService("apigateway.amazonaws.com"), allow("\"" + action + "\"", resource)).arn();
    }

    private String createQueue(String account, String name) {
        return RequestScopes.callAs(account, REGION, () -> {
            sqs.createQueue(name, Map.of(), Map.of(), REGION);
            return sqs.getQueueUrl(name, REGION, account);
        });
    }

    private long messages(String account, String name) {
        String url = RequestScopes.callAs(account, REGION, () -> sqs.getQueueUrl(name, REGION, account));
        Map<String, String> attributes = RequestScopes.callAs(account, REGION,
                () -> sqs.getQueueAttributes(url, List.of("ApproximateNumberOfMessages"), REGION));
        return Long.parseLong(attributes.get("ApproximateNumberOfMessages"));
    }

    private Response invoke(String apiId, String body) {
        return given().contentType("application/json").body(body)
                .post("/execute-api/" + apiId + "/test/send").then().extract().response();
    }

    private Response signedInvoke(String apiId, String policy, String body) throws Exception {
        AccessKey user = account.user(policy);
        String path = "/execute-api/" + apiId + "/test/send";
        URI endpoint = AwsTestClients.endpoint();
        Map<String, String> headers = ExecuteApiRequestSigner.signedHeaders("POST", path, Map.of(),
                endpoint.getHost() + ":" + endpoint.getPort(), body.getBytes(StandardCharsets.UTF_8),
                user.accessKeyId(), user.secretAccessKey(), REGION, Instant.now());
        return given().headers(headers).contentType("application/json").body(body).post(path).then().extract()
                .response();
    }

    private static String queueArn(String account, String name) {
        return "arn:aws:sqs:" + REGION + ":" + account + ":" + name;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
