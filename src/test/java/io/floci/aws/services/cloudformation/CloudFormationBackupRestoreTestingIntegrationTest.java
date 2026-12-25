package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Restore testing plans of AWS Backup and their selections in a stack, and who may have one take a role. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationBackupRestoreTestingIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String SELECTION = "AWS::Backup::RestoreTestingSelection";
    private static final String PLANS = "/restore-testing/plans";
    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";

    /** A resource made after the selection that a caller without a right to SNS is refused. */
    private static final String REFUSED = """
            ,"Refused":{"Type":"AWS::SNS::Topic","DependsOn":"Selection"}""";

    /** The properties of the plan and of the selection that change. */
    private record Settings(String plan, String selection) {
    }

    private static final Settings OLD = new Settings("""
            "ScheduleExpression":"cron(0 5 ? * * *)","ScheduleExpressionTimezone":"Europe/Berlin","StartWindowHours":8,
            "RecoveryPointSelection":{"Algorithm":"LATEST_WITHIN_WINDOW","RecoveryPointTypes":["SNAPSHOT"],
              "IncludeVaults":["*"],"SelectionWindowDays":10},
            "Tags":[{"Key":"kept","Value":"1"},{"Key":"changed","Value":"old"},{"Key":"dropped","Value":"x"}]""", """
            "ProtectedResourceConditions":{"StringEquals":[{"Key":"aws:ResourceTag/backup","Value":"nightly"}]},
            "RestoreMetadataOverrides":{"availabilityZone":"us-east-1a"},"ValidationWindowHours":4""");

    /** Leaves out what an update keeps, and empties the conditions, which AWS takes together with no ARN. */
    private static final Settings NEW = new Settings("""
            "ScheduleExpression":"cron(0 6 ? * * *)",
            "RecoveryPointSelection":{"Algorithm":"RANDOM_WITHIN_WINDOW","RecoveryPointTypes":["SNAPSHOT","CONTINUOUS"],
              "IncludeVaults":["*"]},
            "Tags":[{"Key":"kept","Value":"1"},{"Key":"changed","Value":"new"}]""", """
            "ProtectedResourceConditions":{},"ProtectedResourceArns":[
              {"Fn::Sub":"arn:aws:ec2:us-east-1:${AWS::AccountId}:volume/vol-1"}]""");

    private final String plan = "plan_" + suffix;
    private String first;
    private String second;

    @BeforeEach
    void roles() {
        first = serviceRole("first", allow("ec2:*"));
        second = serviceRole("second", allow("ec2:*"));
    }

    @Test
    void aPlanAndItsSelectionChangeInPlace() {
        Map<String, String> caller = caller(STACKS_ONLY, onPlans("backup:*"), passes("*", "restore-testing.backup"));
        deploy("CreateStack", caller, template(plan, first, OLD, ""), "CREATE_COMPLETE");
        String arn = plan(plan).getString("RestoreTestingPlanArn");
        assertEquals(List.of("plan=" + plan, "selection=" + plan + "|chosen", "arn=" + arn), outputs());
        assertHasOldSettings(arn);

        deploy("UpdateStack", caller, template(plan, second, NEW, REFUSED), "UPDATE_ROLLBACK_COMPLETE");
        assertHasOldSettings(arn);

        deploy("UpdateStack", caller, template(plan, second, NEW, ""), "UPDATE_COMPLETE");
        JsonPath changed = plan(plan);
        assertEquals(arn, changed.getString("RestoreTestingPlanArn"));
        assertEquals("cron(0 6 ? * * *)", changed.getString("ScheduleExpression"));
        assertEquals("RANDOM_WITHIN_WINDOW", changed.getString("RecoveryPointSelection.Algorithm"));
        // The template has dropped these.
        assertEquals("Europe/Berlin", changed.getString("ScheduleExpressionTimezone"));
        assertEquals(8, changed.getInt("StartWindowHours"));
        assertEquals(10, changed.getInt("RecoveryPointSelection.SelectionWindowDays"));
        assertEquals(Map.of("kept", "1", "changed", "new"), tags(arn));
        JsonPath selection = selection(plan);
        assertEquals(second, selection.getString("IamRoleArn"));
        assertEquals(List.of("arn:aws:ec2:us-east-1:" + account + ":volume/vol-1"),
                selection.getList("ProtectedResourceArns"));
        assertEquals(4, selection.getInt("ValidationWindowHours"));

        String renamed = plan + "_b";
        deploy("UpdateStack", caller, template(renamed, second, NEW, ""), "UPDATE_COMPLETE");
        assertNotEquals(arn, plan(renamed).getString("RestoreTestingPlanArn"));
        assertEquals(second, selection(renamed).getString("IamRoleArn"));
        backup(PLANS + "/" + plan).statusCode(400);

        deleteStack(caller);
        backup(PLANS).statusCode(200).body("RestoreTestingPlans", hasSize(0));
    }

    private void assertHasOldSettings(String arn) {
        JsonPath held = plan(plan);
        assertEquals(arn, held.getString("RestoreTestingPlanArn"));
        assertEquals("cron(0 5 ? * * *)", held.getString("ScheduleExpression"));
        assertEquals("Europe/Berlin", held.getString("ScheduleExpressionTimezone"));
        assertEquals(8, held.getInt("StartWindowHours"));
        assertEquals("LATEST_WITHIN_WINDOW", held.getString("RecoveryPointSelection.Algorithm"));
        assertEquals(List.of("SNAPSHOT"), held.getList("RecoveryPointSelection.RecoveryPointTypes"));
        assertEquals(10, held.getInt("RecoveryPointSelection.SelectionWindowDays"));
        assertEquals(Map.of("kept", "1", "changed", "old", "dropped", "x"), tags(arn));
        JsonPath selection = selection(plan);
        assertEquals(first, selection.getString("IamRoleArn"));
        assertEquals("EBS", selection.getString("ProtectedResourceType"));
        assertEquals(List.of("*"), selection.getList("ProtectedResourceArns"));
        assertEquals("nightly", selection.getString("ProtectedResourceConditions.StringEquals[0].Value"));
        assertEquals("us-east-1a", selection.getString("RestoreMetadataOverrides.availabilityZone"));
        assertEquals(4, selection.getInt("ValidationWindowHours"));
    }

    @Test
    void aSelectionTakesOnlyARoleItsCallerMayPassToRestoreTesting() {
        assertCreateRefused(caller(STACKS_ONLY, onPlans("backup:*"), passes("*", "backup")),
                template(plan, first, OLD, ""), "iam:PassRole", first);
        backup(PLANS).statusCode(200).body("RestoreTestingPlans", hasSize(0));
    }

    @Test
    void anUpdateIsRefusedARoleItsCallerMayNotPass() {
        Map<String, String> caller = caller(STACKS_ONLY, onPlans("backup:*"),
                passes(first, "restore-testing.backup"));
        deploy("CreateStack", caller, template(plan, first, OLD, ""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, template(plan, second, NEW, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("iam:PassRole"));
        assertHasOldSettings(plan(plan).getString("RestoreTestingPlanArn"));
        deleteStack(root);
    }

    @Test
    void tagsNeedTheRightToThePlanTheyAreOn() {
        deploy("CreateStack", root, template(plan, first, OLD, ""), "CREATE_COMPLETE");
        String arn = plan(plan).getString("RestoreTestingPlanArn");
        Map<String, String> caller = caller(STACKS_ONLY, onPlans("backup:*"), passes("*", "restore-testing.backup"),
                statement("Deny", "backup:TagResource", arn));
        deploy("UpdateStack", caller, template(plan, first, NEW, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("backup:TagResource on resource: " + arn));
        assertHasOldSettings(arn);
        deleteStack(root);
    }

    @Test
    void cloudControlNamesASelectionByItsPlanAndItsOwnName() {
        deploy("CreateStack", root, template(plan, first, OLD, ""), "CREATE_COMPLETE");
        String auth = auth(account, "cloudcontrolapi");
        String token = control("CreateResource", """
                {"TypeName":"%s","DesiredState":"%s"}""".formatted(SELECTION, """
                {"RestoreTestingPlanName":"%s","RestoreTestingSelectionName":"more","ProtectedResourceType":"S3",
                 "IamRoleArn":"%s"}""".formatted(plan, first).replace("\n", "").replace("\"", "\\\"")))
                .getString("ProgressEvent.RequestToken");
        JsonNode progress = CloudControlWaits.awaitCreateProgress(token, CONTENT_TYPE, auth, Duration.ofSeconds(30));
        assertEquals("SUCCESS", progress.path("OperationStatus").asString(), progress::toString);
        assertEquals(plan + "|more", progress.path("Identifier").asString());
        backup(PLANS + "/" + plan + "/selections/more").statusCode(200)
                .body("RestoreTestingSelection.IamRoleArn", equalTo(first));

        // A plan with a selection the stack does not know cannot be deleted.
        cfn("DeleteStack", root).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        given().header("Authorization", auth(account, "backup")).delete(PLANS + "/" + plan + "/selections/more")
                .then().statusCode(204);
        deleteStack(root);
        backup(PLANS).statusCode(200).body("RestoreTestingPlans", hasSize(0));
    }

    private JsonPath control(String operation, String body) {
        return given().contentType(CONTENT_TYPE).header("Authorization", auth(account, "cloudcontrolapi"))
                .header("X-Amz-Target", "CloudApiService." + operation).body(body).when().post("/").then()
                .statusCode(200).extract().jsonPath();
    }

    private String onPlans(String action) {
        return statement("Allow", action, "arn:aws:backup:us-east-1:" + account + ":restore-testing-plan:*");
    }

    private static String passes(String role, String service) {
        return """
                {"Effect":"Allow","Action":"iam:PassRole","Resource":"%s",
                 "Condition":{"StringEquals":{"iam:PassedToService":"%s.amazonaws.com"}}}""".formatted(role, service);
    }

    private ValidatableResponse backup(String path) {
        return given().header("Authorization", auth(account, "backup")).get(path).then();
    }

    private JsonPath plan(String name) {
        return backup(PLANS + "/" + name).statusCode(200).extract().jsonPath().setRootPath("RestoreTestingPlan");
    }

    private JsonPath selection(String planName) {
        return backup(PLANS + "/" + planName + "/selections/chosen").statusCode(200).extract().jsonPath()
                .setRootPath("RestoreTestingSelection");
    }

    private Map<String, String> tags(String arn) {
        return StackTags.others(given().header("Authorization", auth(account, "backup")).get("/tags/{arn}/", arn).then()
                .statusCode(200).extract().jsonPath().getMap("Tags"));
    }

    private List<String> outputs() {
        String text = cfn("DescribeStacks", root).when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("**.find { it.OutputKey == 'All' }.OutputValue");
        return List.of(text.split(","));
    }

    private static String template(String plan, String role, Settings settings, String more) {
        return """
                {"Resources":{
                  "Plan":{"Type":"AWS::Backup::RestoreTestingPlan","Properties":{"RestoreTestingPlanName":"%s",%s}},
                  "Selection":{"Type":"%s","Properties":{"RestoreTestingPlanName":{"Ref":"Plan"},
                    "RestoreTestingSelectionName":"chosen","ProtectedResourceType":"EBS","IamRoleArn":"%s",%s}}%s},
                 "Outputs":{"All":{"Value":{"Fn::Sub":
                   "plan=${Plan},selection=${Selection},arn=${Plan.RestoreTestingPlanArn}"}}}}
                """.formatted(plan, settings.plan(), SELECTION, role, settings.selection(), more);
    }
}
