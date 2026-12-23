package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.WebSocketTestSupport;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An API Gateway integration calls Secrets Manager as the role its credentials name, or as API Gateway itself without
 * any, which is who Secrets Manager acts for as it uses a secret's key ("it acts on behalf of the user who is accessing
 * or updating the secret value") and who needs {@code secretsmanager:GetSecretValue} on each secret of a batch.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecretsManagerApiGatewayCallerIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String VALUE = "integration-value";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anIntegrationsRoleNeedsKmsDecryptOnTheSecretsKey() {
        String key = json("kms", "TrentService.CreateKey", Map.of()).statusCode(200).extract()
                .path("KeyMetadata.Arn");
        String secret = secret(key);
        Map<String, Object> read = allow("secretsmanager:GetSecretValue", "*");

        String refusing = role(read);
        Response refused = call(restApi("GetSecretValue", refusing), Map.of("SecretId", secret));
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("assumed-role/" + refusing.substring(refusing.lastIndexOf('/') + 1)
                + " is not authorized to perform: kms:Decrypt on resource: " + key), refused.asString());

        Response answered = call(restApi("GetSecretValue", role(read, allow("kms:Decrypt", key))),
                Map.of("SecretId", secret));
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals(VALUE, answered.jsonPath().getString("SecretString"));
    }

    @Test
    void anIntegrationsRoleReadsOnlyTheSecretsOfABatchItMay() {
        String permitted = secret(null);
        String refused = secret(null);
        String role = role(allow("secretsmanager:BatchGetSecretValue", "*"),
                allow("secretsmanager:GetSecretValue", permitted));

        Response batch = call(restApi("BatchGetSecretValue", role), Map.of("SecretIdList",
                List.of(permitted, refused)));

        assertEquals(200, batch.statusCode(), batch.asString());
        assertEquals(List.of(permitted), batch.jsonPath().getList("SecretValues.ARN"), batch.asString());
        assertEquals(List.of(refused), batch.jsonPath().getList("Errors.SecretId"), batch.asString());
        assertFalse(batch.jsonPath().getList("Errors.ErrorCode").isEmpty());
    }

    /** A service principal has no policies of its own, so what the key's policy says of it decides. */
    @Test
    void anIntegrationWithoutARoleNeedsTheSecretsKeyPolicyToNameApiGateway() {
        String key = json("kms", "TrentService.CreateKey", Map.of()).statusCode(200).extract()
                .path("KeyMetadata.Arn");
        String secret = secret(key);
        json("secretsmanager", "secretsmanager.PutResourcePolicy", Map.of("SecretId", secret, "ResourcePolicy",
                policy(allowApiGateway("secretsmanager:GetSecretValue", "arn:aws:execute-api:*:*:*")))).statusCode(200);
        String api = restApi("GetSecretValue", null);

        Response refused = call(api, Map.of("SecretId", secret));
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("AccessDeniedException"), refused.asString());
        assertTrue(refused.asString().contains("kms:Decrypt"), refused.asString());

        keyPolicy(key, allowApiGateway("kms:Decrypt", "arn:aws:execute-api:us-east-1:" + ACCOUNT + ":other/*"));
        assertEquals(400, call(api, Map.of("SecretId", secret)).statusCode());

        keyPolicy(key, allowApiGateway("kms:Decrypt", "arn:aws:execute-api:us-east-1:" + ACCOUNT + ":" + api + "/*"));
        Response answered = call(api, Map.of("SecretId", secret));
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals(VALUE, answered.jsonPath().getString("SecretString"));
    }

    private static Map<String, Object> allowApiGateway(String action, String sourceArn) {
        return Map.of("Effect", "Allow", "Principal", Map.of("Service", "apigateway.amazonaws.com"),
                "Action", action, "Resource", "*",
                "Condition", Map.of("ArnLike", Map.of("aws:SourceArn", sourceArn)));
    }

    private static void keyPolicy(String key, Map<String, Object> statement) {
        json("kms", "TrentService.PutKeyPolicy", Map.of("KeyId", key, "PolicyName", "default", "Policy",
                policy(Map.of("Effect", "Allow", "Principal", Map.of("AWS", "arn:aws:iam::" + ACCOUNT + ":root"),
                        "Action", "kms:*", "Resource", "*"), statement))).statusCode(200);
    }

    @SafeVarargs
    private static String policy(Map<String, Object>... statements) {
        return JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                "Statement", List.of(statements)));
    }

    private static Map<String, Object> allow(String action, String resource) {
        return Map.of("Effect", "Allow", "Action", action, "Resource", resource);
    }

    @SafeVarargs
    private String role(Map<String, Object>... statements) {
        return WebSocketTestSupport.createRole(cleanup, baseUri.getPort(), ACCOUNT, "apigateway.amazonaws.com",
                policy(statements));
    }

    private String secret(String key) {
        Map<String, Object> request = new HashMap<>(Map.of("Name", "api-" + UUID.randomUUID(),
                "SecretString", VALUE));
        if (key != null) {
            request.put("KmsKeyId", key);
        }
        String arn = json("secretsmanager", "secretsmanager.CreateSecret", request).statusCode(200).extract()
                .path("ARN");
        cleanup.register(() -> json("secretsmanager", "secretsmanager.DeleteSecret",
                Map.of("SecretId", arn, "ForceDeleteWithoutRecovery", true)).statusCode(200));
        return arn;
    }

    private static ValidatableResponse json(String scope, String target, Map<String, Object> body) {
        return given().header("Authorization", auth(ACCOUNT, scope)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then();
    }

    /**
     * A REST API whose {@code POST /call} passes its body to {@code action} as {@code role}, or as API Gateway for
     * null, and a refusal through as 400.
     */
    private String restApi(String action, String role) {
        String api = create("/restapis", Map.of("name", "sm-api"), "id");
        cleanup.register(() -> management().delete("/restapis/" + api));
        String root = management().get("/restapis/" + api + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String resource = create("/restapis/" + api + "/resources/" + root, Map.of("pathPart", "call"), "id");
        String method = "/restapis/" + api + "/resources/" + resource + "/methods/POST";
        put(method, Map.of("authorizationType", "NONE"));
        Map<String, Object> integration = new HashMap<>(Map.of("type", "AWS", "httpMethod", "POST",
                "uri", "arn:aws:apigateway:" + REGION + ":secretsmanager:action/" + action));
        if (role != null) {
            integration.put("credentials", role);
        }
        put(method + "/integration", integration);
        for (String status : List.of("200", "400")) {
            put(method + "/responses/" + status, Map.of());
            put(method + "/integration/responses/" + status,
                    Map.of("selectionPattern", "200".equals(status) ? "" : status));
        }
        String deployment = create("/restapis/" + api + "/deployments", Map.of(), "id");
        create("/restapis/" + api + "/stages", Map.of("stageName", "dev", "deploymentId", deployment), "stageName");
        return api;
    }

    private Response call(String api, Map<String, Object> body) {
        return given().port(baseUri.getPort()).contentType("application/json").body(body)
                .post("/restapis/" + api + "/dev/_user_request_/call");
    }

    private RequestSpecification management() {
        return WebSocketTestSupport.signed(ACCOUNT, REGION, "apigateway").port(baseUri.getPort());
    }

    private String create(String path, Map<String, Object> body, String idMember) {
        return management().contentType(ContentType.JSON).body(new HashMap<>(body)).post(path)
                .then().statusCode(201).extract().path(idMember);
    }

    private void put(String path, Map<String, Object> body) {
        management().contentType(ContentType.JSON).body(new HashMap<>(body)).put(path).then().statusCode(201);
    }
}
