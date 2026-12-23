package io.floci.aws.services.lambda;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;

import java.util.LinkedHashMap;
import java.util.Map;

import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;

/** The Lambda REST calls this package's integration tests set functions up with, each signed for an account. */
final class LambdaRestFixtures {

    static final String REGION = "us-east-1";

    private LambdaRestFixtures() {
    }

    /** A Lambda REST request signed with {@code accessKeyId}, an account id or an IAM user's access key. */
    static RequestSpecification lambda(String accessKeyId) {
        return given()
                .header("Authorization", authorization(accessKeyId, "lambda"))
                .contentType("application/json");
    }

    /** Creates the function {@code name} of {@code account}, registering its deletion with {@code cleanup}; its ARN. */
    static String createFunction(PartitionCleanup cleanup, String account, String name) {
        String role = createExecutionRole(cleanup, account);
        lambda(account)
                .body("""
                        {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler",
                         "Role":"%s"}""".formatted(name, role))
        .when()
                .post("/2015-03-31/functions")
        .then()
                .statusCode(201);
        // 404 where the test deleted it itself.
        cleanup.register(() -> lambda(account).delete("/2015-03-31/functions/{name}", name)
                .then().statusCode(anyOf(is(204), is(404))));
        return "arn:aws:lambda:" + REGION + ":" + account + ":function:" + name;
    }

    /** A role Lambda can assume in {@code account}, as IAM enforcement wants of a function's role; its ARN. */
    private static String createExecutionRole(PartitionCleanup cleanup, String account) {
        String name = "lambda-exec-" + suffix();
        iam(account, "CreateRole", Map.of("RoleName", name,
                "AssumeRolePolicyDocument", IamTestPolicies.LAMBDA_TRUST_POLICY)).statusCode(200);
        cleanup.register(() -> iam(account, "DeleteRole", Map.of("RoleName", name)).statusCode(200));
        return "arn:aws:iam::" + account + ":role/" + name;
    }

    /** Publishes version 1 of the function {@code name} of {@code account} and points the alias {@code alias} at it. */
    static void publishVersionAndAlias(String account, String name, String alias) {
        lambda(account).body("{}").post("/2015-03-31/functions/{name}/versions", name).then().statusCode(201);
        lambda(account)
                .body("{\"Name\":\"" + alias + "\",\"FunctionVersion\":\"1\"}")
                .post("/2015-03-31/functions/{name}/aliases", name)
        .then()
                .statusCode(201);
    }

    /** Adds a statement granting {@code lambda:InvokeFunction} unless {@code grant} names another action. */
    static void addPermission(String account, String functionArn, String qualifier, Map<String, Object> grant) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", "s-" + suffix());
        request.put("Action", "lambda:InvokeFunction");
        request.putAll(grant);
        RequestSpecification spec = lambda(account).body(request);
        if (qualifier != null) {
            spec.queryParam("Qualifier", qualifier);
        }
        spec.post("/2015-03-31/functions/{name}/policy", functionArn).then().statusCode(201);
    }

    /** Creates the IAM user {@code userName} with that inline policy, registering its deletion; its access key. */
    static String createUser(PartitionCleanup cleanup, String account, String userName, String policyDocument) {
        iam(account, "CreateUser", Map.of("UserName", userName)).statusCode(200);
        cleanup.register(() -> iam(account, "DeleteUser", Map.of("UserName", userName)).statusCode(200));
        iam(account, "PutUserPolicy", Map.of(
                "UserName", userName,
                "PolicyName", "inline",
                "PolicyDocument", policyDocument)).statusCode(200);
        cleanup.register(() -> iam(account, "DeleteUserPolicy",
                Map.of("UserName", userName, "PolicyName", "inline")).statusCode(200));
        String accessKeyId = iam(account, "CreateAccessKey", Map.of("UserName", userName))
                .statusCode(200)
                .extract().path("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId");
        cleanup.register(() -> iam(account, "DeleteAccessKey",
                Map.of("UserName", userName, "AccessKeyId", accessKeyId)).statusCode(200));
        return accessKeyId;
    }

    static ValidatableResponse iam(String account, String action, Map<String, String> params) {
        RequestSpecification spec = given()
                .header("Authorization", authorization(account, "iam"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("Version", "2010-05-08");
        params.forEach(spec::formParam);
        return spec.when().post("/").then();
    }

    static String authorization(String accessKeyId, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20261011/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
