package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.CreateIntegrationResponse;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
    private static final String ACCOUNT = "000000000000";
    private static final String FOREIGN = "444455556666";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";

    @Inject
    SqsService sqs;

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void sqsSendMessageIsRefusedWhenTheRoleMayNotSend() throws Exception {
        String queue = "sqs-role-denied-" + suffix();
        String queueUrl = createQueue(ACCOUNT, queue);
        String role = role("sqs:ReceiveMessage", queueArn(ACCOUNT, queue));
        String apiId = api("AWS_PROXY", "SQS-SendMessage", role, "NONE", sendParameters(queueUrl));

        Response response = invoke(apiId, "{\"msg\":\"denied\"}");

        assertEquals(403, response.statusCode(), response.asString());
        assertEquals("AccessDenied", response.jsonPath().getString("Error.Code"), response.asString());
        assertEquals(0L, messages(ACCOUNT, queue));
    }

    @Test
    void sqsSendMessageIsSentWhenTheRoleMaySend() throws Exception {
        String queue = "sqs-role-allowed-" + suffix();
        String queueUrl = createQueue(ACCOUNT, queue);
        String role = role("sqs:SendMessage", queueArn(ACCOUNT, queue));
        String apiId = api("AWS_PROXY", "SQS-SendMessage", role, "NONE", sendParameters(queueUrl));

        Response response = invoke(apiId, "{\"msg\":\"allowed\"}");

        assertEquals(200, response.statusCode(), response.asString());
        assertEquals(1L, messages(ACCOUNT, queue));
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
        String queueUrl = createQueue(ACCOUNT, queue);
        String queueArn = queueArn(ACCOUNT, queue);
        try (SignedIamUsers.User denied = SignedIamUsers.createUser(endpoint, "pt-denied-", "p", invokeAnd(
                "sqs:ReceiveMessage", queueArn))) {
            String apiId = api("AWS_PROXY", "SQS-SendMessage", PASSTHROUGH, "AWS_IAM", sendParameters(queueUrl));
            Response response = signedInvoke(apiId, denied, "{\"msg\":\"denied\"}");
            assertEquals(403, response.statusCode(), response.asString());
            assertEquals(true, response.asString().contains("sqs:SendMessage"), response.asString());
            assertEquals(0L, messages(ACCOUNT, queue));
        }
        try (SignedIamUsers.User allowed = SignedIamUsers.createUser(endpoint, "pt-allowed-", "p", invokeAnd(
                "sqs:SendMessage", queueArn))) {
            String apiId = api("AWS_PROXY", "SQS-SendMessage", PASSTHROUGH, "AWS_IAM", sendParameters(queueUrl));
            Response response = signedInvoke(apiId, allowed, "{\"msg\":\"allowed\"}");
            assertEquals(200, response.statusCode(), response.asString());
            assertEquals(1L, messages(ACCOUNT, queue));
        }
    }

    /** Lets API Gateway send to a queue of the other account for the route {@code source} names. */
    private void allowApiGateway(String queue, String queueUrl, String source) {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"apigateway.amazonaws.com\"},\"Action\":\"sqs:SendMessage\","
                + "\"Resource\":\"" + queueArn(FOREIGN, queue) + "\",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\""
                + "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + source + "\"}}}]}";
        RequestScopes.runAs(FOREIGN, REGION, () -> sqs.setQueueAttributes(queueUrl, Map.of("Policy", policy), REGION));
    }

    private String api(String type, String subtype, String credentials, String authorizationType,
                       Map<String, String> parameters) {
        return api(type, subtype, credentials, authorizationType, parameters, "POST /send");
    }

    private String api(String type, String subtype, String credentials, String authorizationType,
                       Map<String, String> parameters, String routeKey) {
        try (ApiGatewayV2Client api = client()) {
            String apiId = api.createApi(r -> r.name("svc-" + suffix()).protocolType("HTTP")).apiId();
            CreateIntegrationResponse integration = api.createIntegration(r -> {
                r.apiId(apiId).integrationType(type).integrationSubtype(subtype).payloadFormatVersion("1.0");
                if (credentials != null) {
                    r.credentialsArn(credentials);
                }
                r.requestParameters(parameters);
            });
            api.createRoute(r -> r.apiId(apiId).routeKey(routeKey).authorizationType(authorizationType)
                    .target("integrations/" + integration.integrationId()));
            api.createStage(r -> r.apiId(apiId).stageName("test").autoDeploy(true));
            return apiId;
        }
    }

    private static Map<String, String> sendParameters(String queueUrl) {
        return Map.of("QueueUrl", queueUrl, "MessageBody", "$request.body.msg");
    }

    /** The policy of an SQS action on {@code resource} plus execute-api:Invoke, which an AWS_IAM route also needs. */
    private static String invokeAnd(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\"},{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\","
                + "\"Resource\":\"*\"}]}";
    }

    private String role(String action, String resource) throws Exception {
        String name = "svc-role-" + suffix();
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                + "\"apigateway.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\"}]}";
        SignedIamUsers.iam(endpoint, "CreateRole", Map.of("RoleName", name, "AssumeRolePolicyDocument", trust))
                .then().statusCode(200);
        SignedIamUsers.iam(endpoint, "PutRolePolicy", Map.of("RoleName", name, "PolicyName", "p",
                "PolicyDocument", policy)).then().statusCode(200);
        return "arn:aws:iam::" + ACCOUNT + ":role/" + name;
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

    private Response signedInvoke(String apiId, SignedIamUsers.User user, String body) throws Exception {
        String path = "/execute-api/" + apiId + "/test/send";
        String host = endpoint.getHost() + ":" + endpoint.getPort();
        Map<String, String> headers = ExecuteApiRequestSigner.signedHeaders("POST", path, Map.of(), host,
                body.getBytes(StandardCharsets.UTF_8), user.accessKeyId(), user.secretAccessKey(), REGION,
                Instant.now());
        return given().headers(headers).contentType("application/json").body(body).post(path).then().extract().response();
    }

    private ApiGatewayV2Client client() {
        return ApiGatewayV2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static String queueArn(String account, String name) {
        return "arn:aws:sqs:" + REGION + ":" + account + ":" + name;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
