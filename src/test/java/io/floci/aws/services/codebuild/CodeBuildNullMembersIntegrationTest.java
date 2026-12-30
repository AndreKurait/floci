package io.floci.aws.services.codebuild;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A member sent as null is one left out when something is made, changed or imported and when a build is started. */
@QuarkusTest
class CodeBuildNullMembersIntegrationTest {

    private static final CodeBuildRequests CODEBUILD = CodeBuildRequests.of("318273645502");
    private static final Map<String, String> VARIABLE = Map.of("name", "STAGE", "value", "test", "type", "PLAINTEXT");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Keeps the builds from running. */
    @InjectMock
    CodeBuildRunner runner;

    @ParameterizedTest
    @ValueSource(strings = {"description", "sourceVersion", "serviceRole", "encryptionKey", "timeoutInMinutes",
            "queuedTimeoutInMinutes", "concurrentBuildLimit", "environment", "logsConfig", "tags"})
    void anUpdateKeepsTheSettingItGivesAsNull(String member) {
        Object before = project("nulls-update").get(member);

        CODEBUILD.call("UpdateProject", "{\"name\":\"nulls-update\",\"" + member + "\":null}").statusCode(200)
                .body("project." + member, equalTo(before));
    }

    @Test
    void aProjectWithANullRoleIsRefusedAsOneWithoutARole() {
        CODEBUILD.call("CreateProject", """
                {"name": "nulls-role", "serviceRole": null, "source": {"type": "NO_SOURCE", "buildspec": "version: 0.2"},
                 "artifacts": {"type": "NO_ARTIFACTS"}, "environment": {"type": "LINUX_CONTAINER",
                     "image": "aws/codebuild/standard:7.0", "computeType": "BUILD_GENERAL1_SMALL"}}""")
                .statusCode(400).body("__type", equalTo("InvalidInputException"))
                .body("message", equalTo("serviceRole is required"));
    }

    @Test
    void aNullInANestedStructureIsLeftOut() {
        project("nulls-nested");

        CODEBUILD.call("UpdateProject", """
                {"name": "nulls-nested", "logsConfig": {"s3Logs": null, "cloudWatchLogs":
                    {"status": "ENABLED", "groupName": "nulls", "streamName": null}}}""").statusCode(200)
                .body("project.logsConfig", equalTo(Map.of("cloudWatchLogs",
                        Map.of("status", "ENABLED", "groupName", "nulls"))));
    }

    @Test
    void aBuildHasTheSettingsOfItsProjectForNullOverrides() {
        project("nulls-build");

        CODEBUILD.call("StartBuild", """
                {"projectName": "nulls-build", "timeoutInMinutes": null, "environmentVariablesOverride": null}""")
                .statusCode(200)
                .body("build.timeoutInMinutes", equalTo(30))
                .body("build.environment.environmentVariables", equalTo(List.of(VARIABLE)));
    }

    @Test
    void aReportGroupLeavesOutANullInItsExportConfig() {
        String arn = CODEBUILD.call("CreateReportGroup", """
                {"name": "nulls-reports", "type": "TEST",
                 "exportConfig": {"exportConfigType": "NO_EXPORT", "s3Destination": null}}""").statusCode(200)
                .body("reportGroup.exportConfig", equalTo(Map.of("exportConfigType", "NO_EXPORT")))
                .extract().path("reportGroup.arn");
        cleanup.register(() -> CODEBUILD.call("DeleteReportGroup", "{\"arn\":\"" + arn + "\"}").statusCode(200));

        CODEBUILD.call("UpdateReportGroup", """
                {"arn": "%s", "exportConfig": {"exportConfigType": "S3",
                    "s3Destination": {"bucket": "reports", "path": null}}}""".formatted(arn)).statusCode(200)
                .body("reportGroup.exportConfig", equalTo(Map.of("exportConfigType", "S3",
                        "s3Destination", Map.of("bucket", "reports"))));
    }

    @Test
    void anImportWithANullShouldOverwriteReplacesTheCredentialAsOneWithoutIt() {
        String credential = "{\"token\":\"%s\",\"serverType\":\"GITHUB\",\"authType\":\"PERSONAL_ACCESS_TOKEN\"%s}";
        String arn = CODEBUILD.call("ImportSourceCredentials", credential.formatted("first", "")).statusCode(200)
                .extract().path("arn");
        cleanup.register(() -> CODEBUILD.call("DeleteSourceCredentials", "{\"arn\":\"" + arn + "\"}").statusCode(200));

        CODEBUILD.call("ImportSourceCredentials", credential.formatted("second", ",\"shouldOverwrite\":null"))
                .statusCode(200).body("arn", equalTo(arn));
        CODEBUILD.call("ImportSourceCredentials", credential.formatted("third", ",\"shouldOverwrite\":false"))
                .statusCode(400).body("__type", equalTo("ResourceAlreadyExistsException"));
    }

    @Test
    void anUpdateWithEmptyValuesRemovesThem() {
        project("nulls-empty");

        CODEBUILD.call("UpdateProject", "{\"name\":\"nulls-empty\",\"description\":\"\",\"tags\":[]}").statusCode(200)
                .body("project.description", equalTo(""))
                .body("project.tags", equalTo(List.of()));
    }

    /** The answer to the creation of the project {@code name}, with a value for every member the cases send as null. */
    private Map<String, Object> project(String name) {
        Map<String, Object> project = CODEBUILD.call("CreateProject", """
                {"name": "%s", "description": "kept", "sourceVersion": "main",
                 "source": {"type": "NO_SOURCE", "buildspec": "version: 0.2"}, "artifacts": {"type": "NO_ARTIFACTS"},
                 "environment": {"type": "LINUX_CONTAINER", "image": "aws/codebuild/standard:7.0",
                     "computeType": "BUILD_GENERAL1_SMALL",
                     "environmentVariables": [{"name": "STAGE", "value": "test", "type": "PLAINTEXT"}]},
                 "serviceRole": "arn:aws:iam::318273645502:role/build", "timeoutInMinutes": 30,
                 "queuedTimeoutInMinutes": 20, "concurrentBuildLimit": 3, "tags": [{"key": "team", "value": "web"}],
                 "encryptionKey": "arn:aws:kms:us-east-1:318273645502:alias/builds",
                 "logsConfig": {"cloudWatchLogs": {"status": "DISABLED"}}}""".formatted(name))
                .statusCode(200).extract().path("project");
        cleanup.register(() -> CODEBUILD.call("DeleteProject", "{\"name\":\"" + name + "\"}").statusCode(200));
        assertEquals("kept", project.get("description"));
        return project;
    }
}
