package io.floci.aws.testing;

import io.restassured.specification.RequestSpecification;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * Functions in us-east-1 for the tests of what an AWS service may invoke, which the function's own policy decides:
 * a function to create, and the one statement of its policy to grant and take away.
 */
public final class ServiceInvokedFunctions {

    private static final String ACCOUNT = "000000000000";
    private static final String STATEMENT = "service-invoke";

    private ServiceInvokedFunctions() {
    }

    /** Creates a function nobody but its account may invoke, registering its deletion, and returns its ARN. */
    public static String create(PartitionCleanup cleanup, int port, String name) {
        String arn = lambda(port)
                .body(Map.of("FunctionName", name, "Runtime", "nodejs22.x", "Handler", "index.handler",
                        "Role", EnforcementFixtures.createLambdaRole(cleanup, port, ACCOUNT),
                        "Code", Map.of("ZipFile",
                                LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => ({});"))))
                .post("/2015-03-31/functions").then().statusCode(201).extract().path("FunctionArn");
        cleanup.register(() -> lambda(port).delete("/2015-03-31/functions/" + name).then().statusCode(204));
        return arn;
    }

    /** Lets {@code principal} invoke the function for {@code sourceArn}, as the guides tell its owner to write it. */
    public static void allow(int port, String functionArn, String principal, String sourceArn) {
        lambda(port)
                .body(Map.of("StatementId", STATEMENT, "Action", "lambda:InvokeFunction", "Principal", principal,
                        "SourceArn", sourceArn, "SourceAccount", ACCOUNT))
                .post(policy(functionArn)).then().statusCode(201);
    }

    /** Takes away what {@link #allow} granted. */
    public static void revoke(int port, String functionArn) {
        lambda(port).delete(policy(functionArn) + "/" + STATEMENT).then().statusCode(204);
    }

    /** The statements of a function's policy that lets {@code principal} invoke it, for a mocked Lambda to answer with. */
    public static List<Map<String, Object>> statements(String principal) {
        return List.of(Map.of("Effect", "Allow", "Principal", Map.of("Service", principal),
                "Action", "lambda:InvokeFunction", "Resource", "*"));
    }

    private static String policy(String functionArn) {
        return "/2015-03-31/functions/" + functionArn.substring(functionArn.lastIndexOf(':') + 1) + "/policy";
    }

    private static RequestSpecification lambda(int port) {
        return given().port(port).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, "lambda"));
    }
}
