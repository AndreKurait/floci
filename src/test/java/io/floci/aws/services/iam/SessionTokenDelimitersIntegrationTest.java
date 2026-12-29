package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.StsException;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With {@code floci.auth.session-token-delimiters}, what follows a session token in a request is not part of it. */
@QuarkusTest
@TestProfile(SessionTokenDelimitersIntegrationTest.Profile.class)
class SessionTokenDelimitersIntegrationTest {
    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final AccessKey user = account.user(IamTestPolicies.allow("\"*\"", "*"));
    private final StsClient sts = account.client(StsClient.builder(), user);

    public static class Profile extends SignedIamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.putAll(DerivedSigningKeyIntegrationTest.enabledOverrides());
            overrides.put("floci.auth.session-token-delimiters", ":,");
            return overrides;
        }
    }

    @Test
    void anAdditionBehindTheTokenIsNotCompared() {
        Credentials session = sts.getSessionToken().credentials();
        for (String addition : List.of("", ":extra", ",more", ":extra,more", ",")) {
            Credentials added = with(session, session.sessionToken() + addition);
            assertTrue(account.client(StsClient.builder(), added).getCallerIdentity().arn()
                    .endsWith(":user/" + user.userName()), addition);
            assertTrue(account.client(S3Client.builder().forcePathStyle(true), added).listBuckets()
                    .sdkHttpResponse().isSuccessful(), addition);
        }
        for (String other : List.of("another-token:extra", session.sessionToken() + "x",
                ":" + session.sessionToken())) {
            StsClient caller = account.client(StsClient.builder(), with(session, other));
            assertEquals(403, assertThrows(StsException.class, caller::getCallerIdentity).statusCode(), other);
        }
    }

    @Test
    void theEndpointsThatVerifyAndDeriveCompareTheSamePart() throws Exception {
        String role = account.role(IamTestPolicies.trust("*", "\"sts:AssumeRole\""),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT).arn();
        Credentials session = sts.assumeRole(request -> request.roleArn(role).roleSessionName("other-session"))
                .credentials();
        for (Map.Entry<String, Integer> token : answers(session).entrySet()) {
            given().contentType("application/json").body(IssuedSessionIntegrationTest.proof(
                            session.accessKeyId(), token.getKey(), session.secretAccessKey()))
                    .post("/_floci/iam/issued-sessions/verify").then().statusCode(token.getValue());
            DerivedSigningKeyIntegrationTest.derive(DerivedSigningKeyIntegrationTest.request(
                    session.accessKeyId(), token.getKey(), "signing")).then().statusCode(token.getValue());
        }
    }

    @Test
    void anApiMethodThatTakesOnlySignedRequestsComparesTheSamePart() throws Exception {
        ApiGatewayClient gateway = account.client(ApiGatewayClient.builder(), user);
        String api = gateway.createRestApi(request -> request.name("token-delimiters")).id();
        String root = gateway.getResources(request -> request.restApiId(api)).items().getFirst().id();
        gateway.putMethod(request -> request.restApiId(api).resourceId(root).httpMethod("GET")
                .authorizationType("AWS_IAM"));
        gateway.putMethodResponse(request -> request.restApiId(api).resourceId(root).httpMethod("GET")
                .statusCode("200"));
        gateway.putIntegration(request -> request.restApiId(api).resourceId(root).httpMethod("GET").type("MOCK")
                .requestTemplates(Map.of("application/json", "{\"statusCode\": 200}")));
        gateway.putIntegrationResponse(request -> request.restApiId(api).resourceId(root).httpMethod("GET")
                .statusCode("200"));
        gateway.createDeployment(request -> request.restApiId(api).stageName("test"));
        Credentials session = sts.getSessionToken().credentials();
        URI endpoint = AwsTestClients.endpoint();
        String path = "/restapis/" + api + "/test/_user_request_/";
        for (Map.Entry<String, Integer> token : answers(session).entrySet()) {
            given().headers(ExecuteApiRequestSigner.signedHeaders("GET", path, Map.of(),
                            endpoint.getHost() + ":" + endpoint.getPort(), new byte[0], session.accessKeyId(),
                            session.secretAccessKey(), "us-east-1", Instant.now()))
                    .header("X-Amz-Security-Token", token.getKey())
                    .get(path).then().statusCode(token.getValue());
        }
    }

    /** The status each form of the session's token gets. */
    private static Map<String, Integer> answers(Credentials session) {
        return Map.of(session.sessionToken(), 200, session.sessionToken() + ":extra", 200,
                session.sessionToken() + "x:extra", 403);
    }

    private static Credentials with(Credentials session, String token) {
        return session.toBuilder().sessionToken(token).build();
    }
}
