package io.floci.aws.testing;

import io.restassured.specification.RequestSpecification;

import java.util.HashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;

/** A Lambda function whose version 1 has the alias {@code live}, and the grants to invoke it. */
public record PublishedFunction(int port, String name, String owner, String region) {

    public static final String ALIAS = "live";

    private static final String FUNCTIONS = "/2015-03-31/functions";

    /**
     * One statement that lets {@code principal} invoke the function, or its alias where {@code qualifier} names one,
     * for {@code sourceArn} of {@code sourceAccount}; without the last two for any request of the principal's.
     */
    public record Grant(String qualifier, String principal, String sourceArn, String sourceAccount) {
    }

    /** Creates the function with its version and alias; {@code cleanup} deletes it. */
    public static PublishedFunction create(PartitionCleanup cleanup, int port, String name, String owner,
                                           String region) {
        PublishedFunction function = new PublishedFunction(port, name, owner, region);
        function.request().body(Map.of("FunctionName", name, "Runtime", "nodejs20.x", "Handler", "index.handler",
                        "Role", EnforcementFixtures.createLambdaRole(cleanup, port, owner),
                        "Code", Map.of("ZipFile",
                                LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => ({});"))))
                .post(FUNCTIONS).then().statusCode(201);
        cleanup.register(() -> function.request().delete(function.path("")).then().statusCode(204));
        function.request().body("{}").post(function.path("/versions")).then().statusCode(201);
        function.request().body(Map.of("Name", ALIAS, "FunctionVersion", "1")).post(function.path("/aliases"))
                .then().statusCode(201);
        return function;
    }

    /** The ARN of the alias. */
    public String arn() {
        return "arn:aws:lambda:" + region + ":" + owner + ":function:" + name + ":" + ALIAS;
    }

    /** The URI under which an integration or an authorizer of API Gateway names the alias. */
    public String invocationUri() {
        return "arn:aws:apigateway:" + region + ":lambda:path" + FUNCTIONS + "/" + arn() + "/invocations";
    }

    /** What {@code GetFunction} answers for the function: 200, or 404 once it is deleted. */
    public int status() {
        return request().get(path("")).statusCode();
    }

    public void allow(String statement, Grant grant) {
        Map<String, String> permission = new HashMap<>(Map.of("StatementId", statement,
                "Action", "lambda:InvokeFunction", "Principal", grant.principal()));
        if (grant.sourceArn() != null) {
            permission.put("SourceArn", grant.sourceArn());
            permission.put("SourceAccount", grant.sourceAccount());
        }
        policy(grant).body(permission).post(path("/policy")).then().statusCode(201);
    }

    /** Takes back what {@link #allow} granted. */
    public void revoke(String statement, Grant grant) {
        policy(grant).delete(path("/policy/" + statement)).then().statusCode(204);
    }

    private RequestSpecification policy(Grant grant) {
        return grant.qualifier() == null ? request() : request().queryParam("Qualifier", grant.qualifier());
    }

    private RequestSpecification request() {
        return given().port(port).header("Authorization", EnforcementFixtures.auth(owner, region, "lambda"))
                .contentType("application/json");
    }

    private String path(String operation) {
        return FUNCTIONS + "/" + name + operation;
    }
}
