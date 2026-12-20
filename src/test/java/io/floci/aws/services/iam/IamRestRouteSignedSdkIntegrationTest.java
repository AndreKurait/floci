package io.floci.aws.services.iam;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.ApiGatewayV2Exception;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real SDK signatures and IAM decisions on the tag route whose label contains an API ARN. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
@Timeout(90)
class IamRestRouteSignedSdkIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void sdkTagRouteChecksItsOperationAndRejectsForgedCredentials() {
        String name = "signed-route-" + UUID.randomUUID();
        String policyName = "tag-access";
        String userName = null;
        String keyId = null;
        String apiId = null;
        boolean policyWritten = false;
        try (IamClient admin = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(c -> c.retryPolicy(RetryPolicy.none())
                        .apiCallTimeout(Duration.ofSeconds(15))).build();
             ApiGatewayV2Client root = api("test", "test")) {
            try {
                apiId = root.createApi(b -> b.name(name).protocolType("HTTP")).apiId();
                String arn = "arn:aws:apigateway:us-east-1::/apis/" + apiId;
                userName = admin.createUser(b -> b.userName(name)).user().userName();
                AccessKey key = admin.createAccessKey(b -> b.userName(name)).accessKey();
                keyId = key.accessKeyId();
                try (ApiGatewayV2Client caller = api(key.accessKeyId(), key.secretAccessKey());
                     ApiGatewayV2Client forged = api(key.accessKeyId(), key.secretAccessKey() + "-wrong")) {
                    ApiGatewayV2Exception denied = assertThrows(ApiGatewayV2Exception.class,
                            () -> caller.tagResource(b -> b.resourceArn(arn).tags(Map.of("stage", "denied"))));
                    assertEquals(403, denied.statusCode());
                    assertTrue(denied.getMessage().contains("apigateway:POST"), denied.getMessage());

                    admin.putUserPolicy(b -> b.userName(name).policyName(policyName).policyDocument("""
                            {"Version":"2012-10-17","Statement":[
                              {"Effect":"Allow","Action":"apigateway:*","Resource":"*"}]}
                            """));
                    policyWritten = true;
                    caller.tagResource(b -> b.resourceArn(arn).tags(Map.of("stage", "allowed")));
                    assertEquals("allowed", root.getTags(b -> b.resourceArn(arn)).tags().get("stage"));

                    ApiGatewayV2Exception invalidSignature = assertThrows(ApiGatewayV2Exception.class,
                            () -> forged.tagResource(b -> b.resourceArn(arn).tags(Map.of("stage", "forged"))));
                    assertEquals(403, invalidSignature.statusCode());
                    assertEquals("allowed", root.getTags(b -> b.resourceArn(arn)).tags().get("stage"));

                    admin.putUserPolicy(b -> b.userName(name).policyName(policyName).policyDocument("""
                            {"Version":"2012-10-17","Statement":[
                              {"Effect":"Allow","Action":"apigateway:*","Resource":"*"},
                              {"Effect":"Deny","Action":"apigateway:POST","Resource":"*"}]}
                            """));
                    ApiGatewayV2Exception explicitDeny = assertThrows(ApiGatewayV2Exception.class,
                            () -> caller.tagResource(b -> b.resourceArn(arn).tags(Map.of("stage", "refused"))));
                    assertEquals(403, explicitDeny.statusCode());
                    assertTrue(explicitDeny.getMessage().contains("apigateway:POST"), explicitDeny.getMessage());
                    assertEquals("allowed", root.getTags(b -> b.resourceArn(arn)).tags().get("stage"));
                }
            } finally {
                if (apiId != null) {
                    String ownedApi = apiId;
                    root.deleteApi(b -> b.apiId(ownedApi));
                }
                if (keyId != null) {
                    String ownedKey = keyId;
                    admin.deleteAccessKey(b -> b.userName(name).accessKeyId(ownedKey));
                }
                if (userName != null) {
                    if (policyWritten) {
                        admin.deleteUserPolicy(b -> b.userName(name).policyName(policyName));
                    }
                    admin.deleteUser(b -> b.userName(name));
                }
            }
        }
    }

    private ApiGatewayV2Client api(String accessKey, String secret) {
        return ApiGatewayV2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secret)))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(c -> c.retryPolicy(RetryPolicy.none())
                        .apiCallTimeout(Duration.ofSeconds(15))).build();
    }
}
