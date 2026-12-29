package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code glue:InstanceUrl} and {@code glue:CredentialVendingMode} are the properties of those names that a request
 * gives a connection, whether its caller or a stack defines it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class GlueConnectionPropertyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ALL = statement("Allow", "*", "*");
    private static final String CREATE = "glue:CreateConnection";
    private static final String UPDATE = "glue:UpdateConnection";
    private static final String OTHERS_ACTIONS = "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + CREATE
            + "\",\"" + UPDATE + "\"]}";
    private static final String ADDRESS = "glue:InstanceUrl";
    private static final String MODE = "glue:CredentialVendingMode";
    private static final String OWN = "https://own.example";
    private static final String OTHER = "https://other.example";
    private static final String AWS_VENDED = "AWS_VENDED";
    private static final String SOURCE_VENDED = "SOURCE_VENDED";

    private final String name = "lake-" + suffix;

    @Test
    void aConnectionIsAllowedByTheAddressItsRequestGives() {
        Map<String, String> caller = caller(OTHERS_ACTIONS,
                on("Allow", "StringEquals", CREATE, ADDRESS, OWN), on("Allow", "StringEquals", UPDATE, ADDRESS, OWN));

        assertDenied(create(caller, property("INSTANCE_URL", OTHER)), CREATE);
        assertDenied(create(caller, property("WAREHOUSE_ID", OWN)), CREATE);
        // Both properties are the address, so an Allow has to name both.
        assertDenied(create(caller, property("INSTANCE_URL", OWN) + ", " + property("URL", OTHER)), CREATE);
        create(caller, property("INSTANCE_URL", OWN) + ", " + property("URL", OWN)).statusCode(200);

        assertDenied(update(caller, property("URL", OTHER)), UPDATE);
        assertDenied(update(caller, ""), UPDATE);
        update(caller, property("URL", OWN)).statusCode(200);
    }

    @Test
    void aConnectionIsDeniedByItsAddressAndByWhoVendsItsCredentials() {
        Map<String, String> address = caller(ALL, on("Deny", "StringEquals", CREATE, ADDRESS, OTHER));
        assertDenied(create(address, property("INSTANCE_URL", OWN) + ", " + property("URL", OTHER)), CREATE);
        create(address, property("INSTANCE_URL", OWN)).statusCode(200);

        Map<String, String> mode = caller(ALL, on("Deny", "StringEquals", UPDATE, MODE, SOURCE_VENDED));
        assertDenied(update(mode, vending(SOURCE_VENDED)), UPDATE);
        update(mode, vending(AWS_VENDED)).statusCode(200);
        update(mode, property("INSTANCE_URL", OWN)).statusCode(200);

        // The key is what the request says, so one that leaves the mode to its default has none.
        Map<String, String> said = caller(ALL, on("Deny", "Null", UPDATE, MODE, "true"));
        assertDenied(update(said, property("INSTANCE_URL", OWN)), UPDATE);
        update(said, vending(AWS_VENDED)).statusCode(200);
    }

    @Test
    void aStackDefinesAConnectionOnlyWithTheAddressThePolicyNames() {
        Map<String, String> caller = caller(OTHERS_ACTIONS,
                on("Allow", "StringEquals", CREATE, ADDRESS, OWN), on("Allow", "StringEquals", UPDATE, ADDRESS, OWN));

        assertCreateRefused(caller, template(property("INSTANCE_URL", OTHER)), CREATE, ":" + account + ":");
        deleteStack(root);
        assertCreateRefused(caller, template(""), CREATE, ":" + account + ":");
        deleteStack(root);
        deploy("CreateStack", caller, template(property("INSTANCE_URL", OWN)), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template(property("INSTANCE_URL", OTHER)), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + UPDATE));
        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                on("Deny", "StringEquals", UPDATE, ADDRESS, OWN)), template(property("INSTANCE_URL", OTHER)), UPDATE);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private ValidatableResponse create(Map<String, String> caller, String properties) {
        return glue("CreateConnection", caller, "{" + input(properties) + "}");
    }

    private ValidatableResponse update(Map<String, String> caller, String properties) {
        return glue("UpdateConnection", caller, "{\"Name\": \"" + name + "\", " + input(properties) + "}");
    }

    private String template(String properties) {
        return resource("AWS::Glue::Connection", "\"CatalogId\": \"" + account + "\", " + input(properties));
    }

    private String input(String properties) {
        return """
                "ConnectionInput": {"Name": "%s", "ConnectionType": "DATABRICKS", "ConnectionProperties": {%s}}"""
                .formatted(name, properties);
    }

    private static String property(String property, String value) {
        return "\"" + property + "\": \"" + value + "\"";
    }

    private static String vending(String mode) {
        return property("CREDENTIAL_VENDING_MODE", mode);
    }

    private static ValidatableResponse glue(String operation, Map<String, String> caller, String body) {
        return given().header("Authorization", caller.get("Authorization").replace("/cloudformation/", "/glue/"))
                .header("X-Amz-Target", "AWSGlue." + operation).contentType("application/x-amz-json-1.1").body(body)
                .post("/").then();
    }

    private static void assertDenied(ValidatableResponse response, String action) {
        response.statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("is not authorized to perform: " + action));
    }

    private static String on(String effect, String operator, String action, String key, String value) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"*","Condition":{"%s":{"%s":"%s"}}}"""
                .formatted(effect, action, operator, key, value);
    }
}
