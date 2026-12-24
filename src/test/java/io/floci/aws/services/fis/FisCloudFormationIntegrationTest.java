package io.floci.aws.services.fis;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The {@code AWS::FIS} types. */
@QuarkusTest
class FisCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String TARGET_ACCOUNT = "111122223333";

    @Inject
    FisService fis;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-fis");

    @Test
    void templatesAndTargetAccountsChangeInPlaceAndRollBack() {
        Stack created = stack.create(experiment("one", ""));
        String id = output(created, "Id");
        assertEquals(id, output(created, "Template"));
        assertEquals(id + "|" + TARGET_ACCOUNT, output(created, "Target"));
        assertHas("one", id);
        JsonNode before = template(id);

        stack.update(experiment("two", CfnStackWaits.failingResourceAfter("Target")), "UPDATE_ROLLBACK_COMPLETE");
        assertHas("one", id);
        assertEquals(before.path("creationTime"), template(id).path("creationTime"));

        Stack updated = stack.update(experiment("two", ""), "UPDATE_COMPLETE");
        assertEquals(id, output(updated, "Id"));
        assertHas("two", id);

        Stack replaced = stack.update(single("three"), "UPDATE_COMPLETE");
        String other = output(replaced, "Id");
        assertNotEquals(id, other);
        assertThrows(AwsException.class, () -> template(id));
        assertEquals("single-account", template(other).at("/experimentOptions/accountTargeting").asString());

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(AwsException.class, () -> template(other));
    }

    @Test
    void anUpdateThatAddsSettingsTakesThemOffWhenItRollsBack() {
        Stack created = stack.create(single("one"));
        String id = output(created, "Id");
        assertFalse(template(id).has("logConfiguration"));

        stack.update(single("two", """
                , "LogConfiguration": {"LogSchemaVersion": 2, "S3Configuration": {"BucketName": "logs"}}""",
                CfnStackWaits.failingResourceAfter("Template")), "UPDATE_ROLLBACK_COMPLETE");
        assertFalse(template(id).has("logConfiguration"));
        assertEquals("one", template(id).path("description").asString());

        stack.update(single("two", """
                , "LogConfiguration": {"LogSchemaVersion": 2, "S3Configuration": {"BucketName": "logs"}}""", ""),
                "UPDATE_COMPLETE");
        stack.update(single("three"), "UPDATE_COMPLETE");
        assertEquals("logs", template(id).at("/logConfiguration/s3Configuration/bucketName").asString());
    }

    private JsonNode template(String id) {
        return fis.getExperimentTemplate(REGION, id).path("experimentTemplate");
    }

    private void assertHas(String value, String id) {
        JsonNode template = template(id);
        assertEquals(value, template.path("description").asString());
        assertEquals("arn:aws:iam::000000000000:role/" + value, template.path("roleArn").asString());
        // The names of targets, parameters and tags are the template's own; the rest has the API's.
        assertEquals(mapper.readTree("""
                {"Machines": {"resourceType": "aws:ec2:instance", "resourceTags": {"Env": "%s"},
                  "filters": [{"path": "State.Name", "values": ["running"]}], "selectionMode": "ALL"}}"""
                .formatted(value)), template.path("targets"));
        assertEquals("aws:ec2:stop-instances", template.at("/actions/Stop/actionId").asString());
        assertEquals("Machines", template.at("/actions/Stop/targets/Instances").asString());
        assertEquals("PT1M", template.at("/actions/Stop/parameters/startInstancesAfterDuration").asString());
        assertEquals("skip", template.at("/experimentOptions/emptyTargetResolutionMode").asString());
        assertEquals("reports-" + value,
                template.at("/experimentReportConfiguration/outputs/s3Configuration/bucketName").asString());
        assertEquals(value, template.at("/tags/Owner").asString());
        assertEquals(1, template.path("targetAccountConfigurationsCount").asInt());

        JsonNode target = fis.getTargetAccountConfiguration(REGION, id, TARGET_ACCOUNT)
                .path("targetAccountConfiguration");
        assertEquals("arn:aws:iam::" + TARGET_ACCOUNT + ":role/" + value, target.path("roleArn").asString());
        assertEquals(value, target.path("description").asString());
    }

    private static String experiment(String value, String more) {
        return """
                {"Resources": {
                  "Template": {"Type": "AWS::FIS::ExperimentTemplate", "Properties": {
                    "Description": "%1$s", "RoleArn": "arn:aws:iam::000000000000:role/%1$s",
                    "StopConditions": [{"Source": "none"}],
                    "Targets": {"Machines": {"ResourceType": "aws:ec2:instance", "ResourceTags": {"Env": "%1$s"},
                      "Filters": [{"Path": "State.Name", "Values": ["running"]}], "SelectionMode": "ALL"}},
                    "Actions": {"Stop": {"ActionId": "aws:ec2:stop-instances", "Targets": {"Instances": "Machines"},
                      "Parameters": {"startInstancesAfterDuration": "PT1M"}}},
                    "ExperimentOptions": {"AccountTargeting": "multi-account", "EmptyTargetResolutionMode": "skip"},
                    "ExperimentReportConfiguration": {
                      "Outputs": {"ExperimentReportS3Configuration": {"BucketName": "reports-%1$s"}}},
                    "Tags": {"Owner": "%1$s"}}},
                  "Target": {"Type": "AWS::FIS::TargetAccountConfiguration", "Properties": {
                    "ExperimentTemplateId": {"Ref": "Template"}, "AccountId": "%2$s",
                    "RoleArn": "arn:aws:iam::%2$s:role/%1$s", "Description": "%1$s"}}%3$s},
                 "Outputs": {"Id": {"Value": {"Fn::GetAtt": ["Template", "Id"]}},
                   "Template": {"Value": {"Ref": "Template"}}, "Target": {"Value": {"Ref": "Target"}}}}"""
                .formatted(value, TARGET_ACCOUNT, more);
    }

    private static String single(String description) {
        return single(description, "", "");
    }

    private static String single(String description, String settings, String more) {
        return """
                {"Resources": {"Template": {"Type": "AWS::FIS::ExperimentTemplate", "Properties": {
                    "Description": "%s", "RoleArn": "arn:aws:iam::000000000000:role/single",
                    "StopConditions": [{"Source": "none"}], "Targets": {},
                    "Actions": {"Wait": {"ActionId": "aws:fis:wait", "Parameters": {"duration": "PT1M"}}}%s}}%s},
                 "Outputs": {"Id": {"Value": {"Ref": "Template"}}}}""".formatted(description, settings, more);
    }
}
