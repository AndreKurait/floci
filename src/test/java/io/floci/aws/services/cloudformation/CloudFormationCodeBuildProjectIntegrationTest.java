package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::CodeBuild::Project}, changed by an update of its stack. */
@QuarkusTest
class CloudFormationCodeBuildProjectIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-project");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** Also what the update gave the project for the first time, which UpdateProject cannot take away again. */
    @Test
    void aFailedUpdateGivesTheProjectBackAsItWas() {
        String name = stack.name();
        String tags = """
                ,"TimeoutInMinutes": 30, "Tags": [{"Key": "stage", "Value": "one"}, {"Key": "old", "Value": "1"}]""";
        String changed = """
                ,"TimeoutInMinutes": 45, "Tags": [{"Key": "stage", "Value": "two"}], "SourceVersion": "main",
                 "ConcurrentBuildLimit": 2, "EncryptionKey": "alias/build",
                 "LogsConfig": {"CloudWatchLogs": {"Status": "DISABLED"}}""";
        stack.create(template(name, "one", tags, ""));
        Map<String, Object> before = project(name);

        stack.update(template(name, "two", changed, CfnStackWaits.failingResourceAfter("Project")),
                "UPDATE_ROLLBACK_COMPLETE");
        Map<String, Object> after = project(name);
        after.put("lastModified", before.get("lastModified"));
        assertEquals(before, after);

        stack.update(template(name, "two", changed, ""), "UPDATE_COMPLETE");
        assertEquals("two", project(name).get("description"));
        assertEquals(List.of(Map.of("key", "stage", "value", "two")), named(name).getList(
                "projects[0].tags.findAll { !it.key.startsWith('aws:') }"));
    }

    @Test
    void anotherNameReplacesTheProject() {
        String first = stack.name() + "-first";
        String second = stack.name() + "-second";
        stack.create(template(first, "one", ""));

        stack.update(template(second, "two", CfnStackWaits.failingResourceAfter("Project")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("one", project(first).get("description"));
        assertEquals(List.of(second), missing(second));

        stack.update(template(second, "two", ""), "UPDATE_COMPLETE");
        assertEquals("two", project(second).get("description"));
        assertEquals(List.of(first), missing(first));
    }

    @Test
    void aNameInUseIsRefusedAndItsProjectStays() {
        String taken = stack.name() + "-taken";
        codeBuild("CreateProject", """
                {"name": "%s", "description": "not the stack's", "serviceRole": "arn:aws:iam::000000000000:role/other",
                 "source": {"type": "NO_SOURCE", "buildspec": "version: 0.2"}, "artifacts": {"type": "NO_ARTIFACTS"},
                 "environment": {"type": "LINUX_CONTAINER", "image": "busybox",
                  "computeType": "BUILD_GENERAL1_SMALL"}}""".formatted(taken));
        try {
            Map<String, Object> before = project(taken);
            stack.create(template(stack.name(), "one", ""));

            stack.update(template(taken, "two", ""), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(before, project(taken));
            assertEquals("one", project(stack.name()).get("description"));
        } finally {
            codeBuild("DeleteProject", "{\"name\": \"" + taken + "\"}");
        }
    }

    private static Map<String, Object> project(String name) {
        return new HashMap<>(named(name).getMap("projects[0]"));
    }

    private static List<String> missing(String name) {
        return named(name).getList("projectsNotFound");
    }

    private static JsonPath named(String name) {
        return codeBuild("BatchGetProjects", "{\"names\": [\"" + name + "\"]}");
    }

    private static JsonPath codeBuild(String operation, String body) {
        return given().header("X-Amz-Target", "CodeBuild_20161006." + operation)
                .contentType("application/x-amz-json-1.1").body(body).post("/")
                .then().statusCode(200).extract().jsonPath();
    }

    private static String template(String name, String description, String more) {
        return template(name, description, "", more);
    }

    private static String template(String name, String description, String settings, String more) {
        return """
                {"Resources": {"Project": {"Type": "AWS::CodeBuild::Project", "Properties": {
                   "Name": "%s", "Description": "%s", "ServiceRole": "arn:aws:iam::000000000000:role/build",
                   "Artifacts": {"Type": "NO_ARTIFACTS"},
                   "Source": {"Type": "NO_SOURCE", "BuildSpec": "version: 0.2"},
                   "Environment": {"Type": "LINUX_CONTAINER", "ComputeType": "BUILD_GENERAL1_SMALL",
                     "Image": "busybox"}%s}}%s}}""".formatted(name, description, settings, more);
    }
}
