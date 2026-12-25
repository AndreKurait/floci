package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An API of a stack with an OpenAPI definition is made and changed only by who may make what the definition makes, as
 * one imported directly is.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationApiDefinitionIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REST = "AWS::ApiGateway::RestApi";
    private static final String HTTP = "AWS::ApiGatewayV2::Api";
    private static final String IMPORTS = "[\"apigateway:POST\",\"apigateway:PUT\"]";
    private static final String SIGNED = "{\"get\":{\"security\":[{\"iam\":[]}]}}";
    private static final String OPEN = "{\"get\":{\"security\":[{\"iam\":[]}]},\"post\":{}}";

    @ParameterizedTest
    @ValueSource(strings = {REST, HTTP})
    void aRouteWithoutAuthorizationIsMadeOnlyByWhoMayMakeOne(String type) {
        Map<String, String> caller = caller(STACKS_ONLY, allow("apigateway:*"), noOpenRoute(IMPORTS));
        deployRefused("CreateStack", caller, api(type, "first", body(OPEN)), "ROLLBACK_COMPLETE");
        deleteStack(root);

        deploy("CreateStack", caller, api(type, "first", body(SIGNED)), "CREATE_COMPLETE");
        deployRefused("UpdateStack", caller, api(type, "second", body(OPEN)), "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", caller, api(type, "second", body(SIGNED)), "UPDATE_COMPLETE");

        // What somebody else made is imported again by an update of something else, which changes nothing of it.
        deploy("UpdateStack", root, api(type, "second", body(OPEN)), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller, api(type, "third", body(OPEN)), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller, api(type, "third", body(SIGNED)), "UPDATE_COMPLETE");
    }

    /** The template names the same document, so only the document says that the update changes the routes. */
    @ParameterizedTest
    @ValueSource(strings = {REST, HTTP})
    void anUpdateThatImportsAnotherDocumentFromTheSamePlaceIsCheckedWithIt(String type) {
        String bucket = "cfn-definition-" + suffix;
        put(bucket, "");
        put(bucket + "/api.json", definition(SIGNED));
        String location = "\"BodyS3Location\":{\"Bucket\":\"" + bucket + "\",\"Key\":\"api.json\"}";
        Map<String, String> caller = caller(STACKS_ONLY, allow("apigateway:*", "s3:*"), noOpenRoute(IMPORTS));
        deploy("CreateStack", caller, api(type, "first", location), "CREATE_COMPLETE");

        put(bucket + "/api.json", definition(OPEN));
        deployRefused("UpdateStack", caller, api(type, "second", location), "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", root, api(type, "second", location), "UPDATE_COMPLETE");
    }

    /**
     * The rollback of an HTTP API's update puts the former routes back, so it needs what the former definition makes,
     * also where the object that held it holds another by then.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theFormerDefinitionIsPutBackOnlyByWhoMayMakeWhatItMakes(boolean inS3) {
        if (inS3) {
            put("cfn-definition-" + suffix, "");
        }
        Map<String, String> caller = caller(STACKS_ONLY, allow("apigateway:*", "s3:*"), noOpenRoute(IMPORTS));
        deploy("CreateStack", root, api(HTTP, "first", held(inS3, SIGNED)), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, failing(api(HTTP, "second", held(inS3, SIGNED.replace("get", "put")))),
                "UPDATE_ROLLBACK_COMPLETE");

        deploy("UpdateStack", root, api(HTTP, "second", held(inS3, OPEN)), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller, failing(api(HTTP, "third", held(inS3, SIGNED))), "UPDATE_ROLLBACK_FAILED");
    }

    /** AWS does not say which of the two requests gives a new REST API its definition, so either right will do. */
    @ParameterizedTest
    @ValueSource(strings = {"\"apigateway:POST\"", "\"apigateway:PUT\""})
    void aRestApiIsMadeWhereOneOfTheRequestsThatMayMakeItIsAllowed(String denied) {
        deploy("CreateStack", caller(STACKS_ONLY, allow("apigateway:*"), noOpenRoute(denied)),
                api(REST, "first", body(OPEN)), "CREATE_COMPLETE");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ''                                     | ROLLBACK_COMPLETE
            ,"DisableExecuteApiEndpoint":false     | ROLLBACK_COMPLETE
            ,"DisableExecuteApiEndpoint":true      | CREATE_COMPLETE
            """)
    void anHttpApiKeepsItsDefaultEndpointOnlyWhereItsCallerMayMakeOneWithIt(String property, String status) {
        String closedOnly = """
                {"Effect":"Deny","Action":"apigateway:*","Resource":"*",
                 "Condition":{"Bool":{"apigateway:Request/DisableExecuteApiEndpoint":"false"}}}""";
        Map<String, String> caller = caller(STACKS_ONLY, allow("apigateway:*"), closedOnly);
        deploy("CreateStack", caller, api(HTTP, "first", body(SIGNED) + property), status);
        deleteStack(root);

        String closed = body(SIGNED).replaceFirst("\"info\"", """
                "servers":[{"url":"/","x-amazon-apigateway-endpoint-configuration":{
                 "disableExecuteApiEndpoint":true}}],"info\"""");
        deploy("CreateStack", caller, api(HTTP, "first", closed + property), "CREATE_COMPLETE");
    }

    @Test
    void aServiceRoleMakesTheRoutesItMayMake() {
        String role = serviceRole("definitions", allow("apigateway:*") + "," + noOpenRoute(IMPORTS));
        createAs(root, api(REST, "first", body(OPEN)), role);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertRefused();
    }

    private void deployRefused(String action, Map<String, String> caller, String template, String status) {
        deploy(action, caller, template, status);
        assertRefused();
    }

    private void assertRefused() {
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: apigateway:P"));
    }

    private static String noOpenRoute(String actions) {
        return "{\"Effect\":\"Deny\",\"Action\":" + actions + ",\"Resource\":\"*\",\"Condition\":{"
                + "\"ForAnyValue:StringEqualsIgnoreCase\":{\"apigateway:Request/RouteAuthorizationType\":\"NONE\"}}}";
    }

    private String api(String type, String description, String definition) {
        return resource(type, "\"Name\":\"" + stack + "\",\"Description\":\"" + description + "\"," + definition);
    }

    /** {@code template} with a resource that fails once the API is updated. */
    private static String failing(String template) {
        return template.substring(0, template.length() - 2) + """
                ,"Broken":{"Type":"AWS::ApiGateway::Resource","DependsOn":"Resource",
                 "Properties":{"RestApiId":"missing0","ParentId":"missing0","PathPart":"broken"}}}}""";
    }

    private static String body(String path) {
        return "\"Body\":" + definition(path);
    }

    /** The definition in the template, or in the one object of a bucket that every template names. */
    private String held(boolean inS3, String path) {
        if (!inS3) {
            return body(path);
        }
        String bucket = "cfn-definition-" + suffix;
        put(bucket + "/api.json", definition(path));
        return "\"BodyS3Location\":{\"Bucket\":\"" + bucket + "\",\"Key\":\"api.json\"}";
    }

    private static String definition(String path) {
        return """
                {"openapi":"3.0.1","info":{"title":"definition","version":"1"},"paths":{"/a":%s},
                 "components":{"securitySchemes":{"iam":{"type":"apiKey","name":"Authorization","in":"header",
                  "x-amazon-apigateway-authtype":"awsSigv4"}}}}""".formatted(path);
    }

    private void put(String object, String content) {
        given().header("Authorization", auth(account, "s3")).contentType("application/json").body(content)
                .put("/" + object).then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth(account, "s3")).delete("/" + object));
    }
}
