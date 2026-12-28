package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::CodeBuild::ReportGroup} and {@code AWS::CodeBuild::SourceCredential}. */
@QuarkusTest
class CloudFormationCodeBuildReportGroupIntegrationTest {

    private static final String REPORT_GROUP = "arn:aws:codebuild:us-east-1:000000000000:report-group/";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-reports");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aReportGroupIsMadeChangedAndRemovedWithTheStack() {
        String arn = REPORT_GROUP + stack.name();
        assertEquals(arn, output(stack.create(reports("one", "")), "Reports"));
        assertReports(arn, "one");
        stack.update(reports("two", CfnStackWaits.failingResourceAfter("Reports")), "UPDATE_ROLLBACK_COMPLETE");
        assertReports(arn, "one");
        stack.update(reports("two", ""), "UPDATE_COMPLETE");
        assertReports(arn, "two");
        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(arn), reportGroups(arn).getList("reportGroupsNotFound"));
    }

    @Test
    void aCredentialIsMadeOnceAndAnotherKindOfSignInReplacesIt() {
        Stack created = stack.create(credential("OAUTH", "first"));
        String arn = output(created, "Credential");
        assertEquals("OAUTH", credentials().get(arn));
        assertEquals(arn, output(stack.update(credential("OAUTH", "second"), "UPDATE_COMPLETE"), "Credential"));

        String second = stack.name() + "-second";
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        CfnStackWaits.createStack(stacks, second, credential("OAUTH", "other"), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString("already exists"));
        CfnStackWaits.deleteStack(stacks, second);
        assertEquals("OAUTH", credentials().get(arn));

        String other = output(stack.update(credential("PERSONAL_ACCESS_TOKEN", "third"), "UPDATE_COMPLETE"),
                "Credential");
        assertNotEquals(arn, other);
        assertEquals(Map.of(other, "PERSONAL_ACCESS_TOKEN"), credentials());
        CfnStackWaits.deleteStack(stack.name());
        assertEquals(Map.of(), credentials());
    }

    private static void assertReports(String arn, String stage) {
        JsonPath reports = reportGroups(arn);
        reports.setRootPath("reportGroups[0]");
        assertEquals("TEST", reports.getString("type"));
        assertEquals("S3", reports.getString("exportConfig.exportConfigType"));
        assertEquals("reports-" + stage, reports.getString("exportConfig.s3Destination.bucket"));
        assertEquals(List.of(Map.of("key", "stage", "value", stage)),
                StackTags.others(reports.getList("tags"), (Map<String, String> tag) -> tag.get("key")));
    }

    private static JsonPath reportGroups(String arn) {
        return codeBuild("BatchGetReportGroups", "{\"reportGroupArns\": [\"" + arn + "\"]}");
    }

    private static Map<String, String> credentials() {
        List<Map<String, String>> held = codeBuild("ListSourceCredentials", "{}").getList("sourceCredentialsInfos");
        return held.stream().filter(credential -> "BITBUCKET".equals(credential.get("serverType")))
                .collect(Collectors.toMap(credential -> credential.get("arn"),
                        credential -> credential.get("authType")));
    }

    private static JsonPath codeBuild(String operation, String body) {
        return given().header("X-Amz-Target", "CodeBuild_20161006." + operation)
                .contentType("application/x-amz-json-1.1").body(body).post("/")
                .then().statusCode(200).extract().jsonPath();
    }

    private String reports(String stage, String more) {
        return """
                {"Resources": {"Reports": {"Type": "AWS::CodeBuild::ReportGroup", "Properties": {
                   "Name": "%1$s", "Type": "TEST", "ExportConfig": {"ExportConfigType": "S3",
                     "S3Destination": {"Bucket": "reports-%2$s", "Packaging": "ZIP"}},
                   "Tags": [{"Key": "stage", "Value": "%2$s"}]}}%3$s},
                 "Outputs": {"Reports": {"Value": {"Ref": "Reports"}}}}""".formatted(stack.name(), stage, more);
    }

    private static String credential(String kind, String token) {
        return """
                {"Resources": {"Credential": {"Type": "AWS::CodeBuild::SourceCredential", "Properties": {
                   "ServerType": "BITBUCKET", "AuthType": "%s", "Token": "%s"}}},
                 "Outputs": {"Credential": {"Value": {"Ref": "Credential"}}}}""".formatted(kind, token);
    }
}
