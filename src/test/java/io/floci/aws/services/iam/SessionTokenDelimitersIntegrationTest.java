package io.floci.aws.services.iam;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.StsException;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With {@code floci.auth.session-token-delimiters}, what follows a session token in a request is not part of it. */
@QuarkusTest
@TestProfile(SessionTokenDelimitersIntegrationTest.Profile.class)
class SessionTokenDelimitersIntegrationTest {
    private static final String ALL = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}
            """;
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole","Principal":{"AWS":"*"}}]}
            """;
    @TestHTTPResource("/")
    URI endpoint;

    public static class Profile extends SignedIamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.putAll(DerivedSigningKeyIntegrationTest.enabledOverrides());
            overrides.put("floci.auth.session-token-delimiters", ":,");
            return overrides;
        }
    }

    private StsClient sts(AwsCredentials credentials) {
        return StsClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(credentials)).build();
    }

    @Test
    void anAdditionBehindTheTokenIsNotCompared() throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "token-delimiters-", "all", ALL)) {
            Credentials session;
            try (StsClient client = sts(AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()))) {
                session = client.getSessionToken().credentials();
            }
            for (String addition : List.of("", ":extra", ",more", ":extra,more", ",")) {
                AwsCredentials added = with(session, session.sessionToken() + addition);
                try (StsClient client = sts(added);
                     S3Client s3 = S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                             .credentialsProvider(StaticCredentialsProvider.create(added)).build()) {
                    assertTrue(client.getCallerIdentity().arn().endsWith(":user/" + user.name()), addition);
                    assertTrue(s3.listBuckets().sdkHttpResponse().isSuccessful(), addition);
                }
            }
            for (String other : List.of("another-token:extra", session.sessionToken() + "x", ":" + session.sessionToken())) {
                try (StsClient client = sts(with(session, other))) {
                    assertEquals(403, assertThrows(StsException.class, client::getCallerIdentity).statusCode(), other);
                }
            }
        }
    }

    @Test
    void theEndpointsThatVerifyAndDeriveCompareTheSamePart() throws Exception {
        String name = "token-delimiters-" + UUID.randomUUID();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "token-delimiters-", "all", ALL);
             IamClient iam = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1).credentialsProvider(
                     StaticCredentialsProvider.create(AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()))).build();
             StsClient client = sts(AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()))) {
            String role = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument(TRUST)).role().arn();
            try {
                Credentials session = client.assumeRole(request -> request.roleArn(role).roleSessionName("other-session")).credentials();
                for (Map.Entry<String, Integer> token : Map.of(session.sessionToken(), 200,
                        session.sessionToken() + ":extra", 200, session.sessionToken() + "x:extra", 403).entrySet()) {
                    given().contentType("application/json").body(IssuedSessionIntegrationTest.proof(
                                    session.accessKeyId(), token.getKey(), session.secretAccessKey()))
                            .post("/_floci/iam/issued-sessions/verify").then().statusCode(token.getValue());
                    DerivedSigningKeyIntegrationTest.derive(DerivedSigningKeyIntegrationTest.request(
                            session.accessKeyId(), token.getKey(), "signing")).then().statusCode(token.getValue());
                }
            } finally {
                iam.deleteRole(request -> request.roleName(name));
            }
        }
    }

    @Test
    void anApiMethodThatTakesOnlySignedRequestsComparesTheSamePart() throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "token-delimiters-", "all", ALL);
             StsClient client = sts(AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()));
             ApiGatewayClient gateway = ApiGatewayClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1).credentialsProvider(
                     StaticCredentialsProvider.create(AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()))).build()) {
            String api = gateway.createRestApi(request -> request.name("token-delimiters")).id();
            try {
                String root = gateway.getResources(request -> request.restApiId(api)).items().getFirst().id();
                gateway.putMethod(request -> request.restApiId(api).resourceId(root).httpMethod("GET").authorizationType("AWS_IAM"));
                gateway.putMethodResponse(request -> request.restApiId(api).resourceId(root).httpMethod("GET").statusCode("200"));
                gateway.putIntegration(request -> request.restApiId(api).resourceId(root).httpMethod("GET").type("MOCK")
                        .requestTemplates(Map.of("application/json", "{\"statusCode\": 200}")));
                gateway.putIntegrationResponse(request -> request.restApiId(api).resourceId(root).httpMethod("GET").statusCode("200"));
                gateway.createDeployment(request -> request.restApiId(api).stageName("test"));
                Credentials session = client.getSessionToken().credentials();
                String path = "/restapis/" + api + "/test/_user_request_/";
                for (Map.Entry<String, Integer> token : Map.of(session.sessionToken(), 200,
                        session.sessionToken() + ":extra", 200, session.sessionToken() + "x:extra", 403).entrySet()) {
                    given().headers(ExecuteApiRequestSigner.signedHeaders("GET", path, Map.of(),
                                    endpoint.getHost() + ":" + endpoint.getPort(), new byte[0], session.accessKeyId(),
                                    session.secretAccessKey(), "us-east-1", Instant.now()))
                            .header("X-Amz-Security-Token", token.getKey())
                            .get(path).then().statusCode(token.getValue());
                }
            } finally {
                gateway.deleteRestApi(request -> request.restApiId(api));
            }
        }
    }

    private static AwsCredentials with(Credentials session, String token) {
        return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(), token);
    }
}
