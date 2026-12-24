package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::ApiGateway::DocumentationPart} and {@code AWS::ApiGateway::DocumentationVersion}. */
@QuarkusTest
class CloudFormationApiDocumentationIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-api-docs");

    @Test
    void documentationChangesInPlaceAndAnotherLocationOrVersionReplacesIt() {
        Stack created = stack.create(template("old", "one", ""));
        String api = output(created, "Api");
        assertEquals(output(created, "Part"), output(created, "PartId"));
        assertEquals("one|" + api, output(created, "Version"));
        assertDocumentation(created, "old", "one");

        stack.update(template("new", "one", CfnStackWaits.failingResourceAfter("Version")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertDocumentation(created, "old", "one");
        Stack changed = stack.update(template("new", "one", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Part"), output(changed, "Part"));
        assertDocumentation(changed, "new", "one");

        Stack replaced = stack.update(template("new", "two", ""), "UPDATE_COMPLETE");
        assertNotEquals(output(changed, "Part"), output(replaced, "Part"));
        assertDocumentation(replaced, "new", "two");
        given().get("/restapis/{api}/documentation/parts/{part}", api, output(changed, "Part"))
                .then().statusCode(404);
        given().get("/restapis/{api}/documentation/versions/one", api).then().statusCode(404);

        assertRefused(part("new", "two", api));
        assertRefused(version("new", "two", api));
    }

    private void assertRefused(String resource) {
        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), second,
                "{\"Resources\": {\"Second\": " + resource + "}}", "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString("already exists"));
        CfnStackWaits.deleteStack(second);
    }

    private static void assertDocumentation(Stack from, String stage, String name) {
        String api = output(from, "Api");
        JsonPath part = read("/restapis/" + api + "/documentation/parts/" + output(from, "Part"));
        assertEquals(Map.of("type", "METHOD", "path", "/" + name, "method", "GET"), part.getMap("location"));
        assertEquals("{\"description\": \"" + stage + "\"}", part.getString("properties"));
        JsonPath version = read("/restapis/" + api + "/documentation/versions/" + name);
        assertEquals("old".equals(stage) ? null : stage, version.getString("description"));
        assertEquals(name, read("/restapis/" + api + "/stages/live").getString("documentationVersion"));
    }

    private static JsonPath read(String path) {
        return given().get(path).then().statusCode(200).extract().jsonPath();
    }

    private static String part(String stage, String name, String api) {
        return """
                {"Type": "AWS::ApiGateway::DocumentationPart", "Properties": {"RestApiId": "%s",
                  "Location": {"Type": "METHOD", "Path": "/%s", "Method": "GET"},
                  "Properties": "{\\"description\\": \\"%s\\"}"}}""".formatted(api, name, stage);
    }

    private static String version(String stage, String name, String api) {
        return """
                {"Type": "AWS::ApiGateway::DocumentationVersion", "Properties": {"RestApiId": "%s", %s
                  "DocumentationVersion": "%s"}}"""
                .formatted(api, "old".equals(stage) ? "" : "\"Description\": \"" + stage + "\",", name);
    }

    private static String template(String stage, String name, String more) {
        String reference = "{\"Ref\": \"Api\"}";
        return """
                {"Resources": {
                  "Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "documented"}},
                  "Part": %s,
                  "Version": %s,
                  "Method": {"Type": "AWS::ApiGateway::Method", "Properties": {"RestApiId": {"Ref": "Api"},
                    "ResourceId": {"Fn::GetAtt": ["Api", "RootResourceId"]}, "HttpMethod": "GET",
                    "AuthorizationType": "NONE", "Integration": {"Type": "MOCK"}}},
                  "Deployment": {"Type": "AWS::ApiGateway::Deployment", "DependsOn": "Method", "Properties": {
                    "RestApiId": {"Ref": "Api"}}},
                  "Live": {"Type": "AWS::ApiGateway::Stage", "DependsOn": "Version", "Properties": {
                    "RestApiId": {"Ref": "Api"}, "DeploymentId": {"Ref": "Deployment"}, "StageName": "live",
                    "DocumentationVersion": "%s"}}%s},
                 "Outputs": {"Api": {"Value": {"Ref": "Api"}}, "Part": {"Value": {"Ref": "Part"}},
                  "PartId": {"Value": {"Fn::GetAtt": ["Part", "DocumentationPartId"]}},
                  "Version": {"Value": {"Ref": "Version"}}}}"""
                .formatted(part(stage, name, "API").replace("\"API\"", reference),
                        version(stage, name, "API").replace("\"API\"", reference), name, more);
    }
}
