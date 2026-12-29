package io.floci.aws.core.common;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.endpoints.Endpoint;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.s3control.S3ControlClient;

import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.deny;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class RestAuthenticationOwnershipIntegrationTest {
    private static final String LIST_LAYERS = allow("\"lambda:ListLayers\"", "*");

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @TestHTTPResource("/")
    URI endpoint;

    @ParameterizedTest
    @ValueSource(strings = {
            "2016-08-19/account-settings",
            "2020-04-22/code-signing-configs",
            "2020-06-30/functions/absent/code-signing-config",
            "2019-09-30/functions/absent/concurrency",
            "2019-09-25/functions/absent/event-invoke-config",
            "2018-10-31/layers",
            "2019-09-30/functions/absent/provisioned-concurrency",
            "2017-03-31/tags/absent",
            "2021-10-31/functions/absent/url",
            "v2/email/contact-lists",
            "v1/clusters",
            "applications",
            "workspaces",
            "2013-04-01/hostedzone",
            "2015-02-01/file-systems",
            "tags/absent",
            "v1/tags/absent",
            "admin"
    })
    void ownedManagementRoutesRefuseUnsignedRequestsBeforeBusinessValidation(String path) {
        Response response = given().get(endpoint.resolve(path));
        assertEquals(403, response.statusCode(), path + ": " + response.asString());
        if (response.contentType().contains("xml")) {
            assertEquals("MissingAuthenticationToken", response.xmlPath().getString("ErrorResponse.Error.Code"));
        } else {
            Map<String, Object> body = response.jsonPath().getMap("$");
            if (body.containsKey("__type")) {
                assertEquals("MissingAuthenticationTokenException", body.get("__type"));
            } else {
                assertEquals("MissingAuthenticationTokenException", response.header("x-amzn-ErrorType"));
                assertEquals(Map.of("message", "Missing Authentication Token"), body);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Basic invalid", "Bearer invalid", "AWS4-HMAC-SHA256 malformed"})
    void sharedTagDispatcherRejectsUnreadableCredentials(String authorization) {
        Response response = given().header("Authorization", authorization).get(endpoint.resolve("tags/absent"));
        assertEquals(400, response.statusCode(), response.asString());
        assertTrue(response.asString().contains("IncompleteSignature"), response.asString());
    }

    @Test
    void unsignedLambdaCreationCannotPublishCodeSigningConfiguration() {
        String description = "ownership-" + UUID.randomUUID();
        LambdaClient client = account.client(LambdaClient.builder());
        Response response = given().contentType("application/json").body(Map.of(
                "Description", description, "AllowedPublishers", Map.of("SigningProfileVersionArns",
                        new String[]{"arn:aws:signer:us-east-1:000000000000:/signing-profiles/test/1234567890"})))
                .post(endpoint.resolve("2020-04-22/code-signing-configs"));
        assertEquals(403, response.statusCode(), response.asString());
        assertFalse(client.listCodeSigningConfigs(request -> request.maxItems(1000)).codeSigningConfigs().stream()
                .anyMatch(config -> description.equals(config.description())));
    }

    @Test
    void signedLambdaSdkStillRequiresAnIdentityGrant() {
        assertNotNull(account.userClient(LambdaClient.builder(), LIST_LAYERS).listLayers());
        LambdaClient denied = account.userClient(LambdaClient.builder(), deny(LIST_LAYERS));
        assertEquals(403, assertThrows(LambdaException.class, denied::listLayers).statusCode());
    }

    @Test
    void presignedLambdaUsesTheSameIdentityPolicyAndSignatureValidation() throws Exception {
        AwsRequestSigner user = account.userSigner("lambda", LIST_LAYERS);
        URI layers = endpoint.resolve("2018-10-31/layers");
        given().urlEncodingEnabled(false).get(user.presignedUri("GET", layers, Map.of(), new byte[0]))
                .then().statusCode(200);
        given().urlEncodingEnabled(false)
                .get(user.withSecret("wrong-secret").presignedUri("GET", layers, Map.of(), new byte[0]))
                .then().statusCode(403);
    }

    @Test
    void oidcRegistrationRemainsUnsignedAndUsesItsOwnValidation() {
        Response response = given().contentType("application/json").body("{}")
                .post(endpoint.resolve("client/register"));
        assertEquals(400, response.statusCode(), response.asString());
        assertFalse(response.asString().contains("MissingAuthenticationToken"), response.asString());
    }

    @Test
    void s3ControlDenialPreservesAccountSettingsAndUsesItsOwnXmlNamespace() {
        String account = "%012d".formatted(Math.floorMod(UUID.randomUUID().getMostSignificantBits(),
                1_000_000_000_000L));
        try (S3ControlClient client = S3ControlClient.builder().region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .endpointProvider(params -> CompletableFuture.completedFuture(Endpoint.builder().url(endpoint).build()))
                .build()) {
            client.putPublicAccessBlock(request -> request.accountId(account)
                    .publicAccessBlockConfiguration(config -> config.blockPublicAcls(true)));
            try {
                Response response = given().header("x-amz-account-id", account).contentType("application/xml")
                        .body("<PublicAccessBlockConfiguration><BlockPublicAcls>false</BlockPublicAcls>"
                                + "</PublicAccessBlockConfiguration>")
                        .put(endpoint.resolve("v20180820/configuration/publicAccessBlock"));
                assertEquals(403, response.statusCode(), response.asString());
                assertEquals("AccessDenied", response.xmlPath().getString("ErrorResponse.Error.Code"));
                assertEquals("Access Denied", response.xmlPath().getString("ErrorResponse.Error.Message"));
                assertTrue(response.asString().contains(AwsNamespaces.S3_CONTROL), response.asString());
                assertTrue(client.getPublicAccessBlock(request -> request.accountId(account))
                        .publicAccessBlockConfiguration().blockPublicAcls());
            } finally {
                client.deletePublicAccessBlock(request -> request.accountId(account));
            }
        }
    }

    @Test
    void unsignedSharedTagWritesCannotChangeSignedSdkResourceTags() {
        ApiGatewayClient client = account.client(ApiGatewayClient.builder());
        String id = client.createRestApi(request -> request.name("tag-ownership-" + UUID.randomUUID())).id();
        String arn = "arn:aws:apigateway:us-east-1::/restapis/" + id;
        client.tagResource(request -> request.resourceArn(arn).tags(Map.of("owner", "original")));
        Response response = given().contentType("application/json")
                .body(Map.of("tags", Map.of("owner", "unverified")))
                .post(endpoint.resolve("tags/" + arn));
        assertEquals(403, response.statusCode(), response.asString());
        assertEquals("original", client.getTags(request -> request.resourceArn(arn)).tags().get("owner"));
    }

    @Test
    void iotJobDataMethodsRetainEndpointAuthenticationWhileManagementRequiresCredentials() {
        given().get(endpoint.resolve("things")).then().statusCode(403);
        Response response = given().get(endpoint.resolve("things/absent/jobs/absent"));
        assertEquals(404, response.statusCode(), response.asString());
        assertFalse(response.asString().contains("MissingAuthenticationToken"), response.asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Basic invalid", "Bearer invalid"})
    void iotJobDataMethodsRetainAlternativeAuthenticationWhileManagementRejectsIt(String authorization) {
        given().header("Authorization", authorization).get(endpoint.resolve("things")).then().statusCode(400);
        Response response = given().header("Authorization", authorization)
                .get(endpoint.resolve("things/absent/jobs/absent"));
        assertEquals(404, response.statusCode(), response.asString());
    }
}
