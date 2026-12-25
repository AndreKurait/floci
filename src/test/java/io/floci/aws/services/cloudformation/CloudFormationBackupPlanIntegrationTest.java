package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.BackupException;
import software.amazon.awssdk.services.backup.model.BackupPlan;
import software.amazon.awssdk.services.backup.model.BackupRule;
import software.amazon.awssdk.services.backup.model.BackupSelection;
import software.amazon.awssdk.services.backup.model.ConditionType;
import software.amazon.awssdk.services.backup.model.DescribeFrameworkResponse;
import software.amazon.awssdk.services.backup.model.GetBackupPlanResponse;
import software.amazon.awssdk.services.backup.model.ReportPlan;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Backup plans, selections, frameworks and report plans of a stack through the AWS SDK. */
@QuarkusTest
class CloudFormationBackupPlanIntegrationTest {

    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-backup");

    @Test
    void aPlanChangesInPlaceAndItsSelectionIsReplaced() {
        Stack created = stack.create(plan("old", ""));
        String id = output(created, "Plan");
        String selection = output(created, "Selection");
        assertPlan(id, "old");
        assertEquals("enabled", held(id).backupPlan().advancedBackupSettings().getFirst().backupOptions()
                .get("WindowsVSS"));
        assertEquals(held(id).backupPlanArn(), output(created, "PlanArn"));
        assertEquals(held(id).versionId(), output(created, "Version"));
        assertEquals(id, output(created, "PlanOfSelection"));
        BackupSelection selected = selection(id, selection);
        assertEquals("arn:aws:iam::000000000000:role/old", selected.iamRoleArn());
        assertEquals(List.of("*"), selected.resources());
        assertEquals("env", selected.listOfTags().getFirst().conditionKey());
        assertEquals(ConditionType.STRINGEQUALS, selected.listOfTags().getFirst().conditionType());
        assertEquals("aws:ResourceTag/env", selected.conditions().stringLike().getFirst().conditionKey());

        stack.update(plan("new", CfnStackWaits.failingResourceAfter("Selection")), "UPDATE_ROLLBACK_COMPLETE");
        assertPlan(id, "old");
        assertEquals("arn:aws:iam::000000000000:role/old", selection(id, selection).iamRoleArn());

        Stack updated = stack.update(plan("new", ""), "UPDATE_COMPLETE");
        assertEquals(id, output(updated, "Plan"));
        assertPlan(id, "new");
        assertNotEquals(selection, output(updated, "Selection"));
        assertEquals("arn:aws:iam::000000000000:role/new", selection(id, output(updated, "Selection")).iamRoleArn());
        assertThrows(BackupException.class, () -> selection(id, selection));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(BackupException.class, () -> held(id));
    }

    @Test
    void aFrameworkAndAReportPlanFollowTheTemplate() {
        Stack created = stack.create(audit("\"FrameworkControls\": [%s]".formatted(control("30")), "CSV", "old", ""));
        String framework = output(created, "Framework");
        String name = framework.replaceAll(".*:|(-[0-9a-f]+){5}$", "");
        assertEquals(List.of("30"), retention(name));
        assertNull(framework(name).frameworkDescription());
        assertEquals("ACTIVE", output(created, "Status"));
        assertEquals(framework(name).creationTime().toString(), output(created, "CreationTime"));
        assertEquals(Map.of("stage", "old", "kept", "1"), tags(framework));
        String report = output(created, "Report");
        String reportName = report.replaceAll(".*:|(-[0-9a-f]+){5}$", "");
        assertReport(reportName, "CSV", null);
        assertEquals(List.of(framework), reportPlan(reportName).reportSetting().frameworkArns());

        String changed = "\"FrameworkDescription\": \"new\", \"FrameworkControls\": [%s]".formatted(control("60"));
        stack.update(audit(changed, "JSON", "new", CfnStackWaits.failingResourceAfter("Report")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("30"), retention(name));
        assertNull(framework(name).frameworkDescription());
        assertEquals(Map.of("stage", "old", "kept", "1"), tags(framework));
        assertReport(reportName, "CSV", null);

        stack.update(audit(changed, "JSON", "new", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("60"), retention(name));
        assertEquals("new", framework(name).frameworkDescription());
        assertEquals(Map.of("stage", "new", "kept", "1"), tags(framework));
        assertReport(reportName, "JSON", "reports");

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(BackupException.class, () -> framework(name));
        assertThrows(BackupException.class, () -> reportPlan(reportName));
    }

    private void assertPlan(String id, String stage) {
        GetBackupPlanResponse held = held(id);
        BackupPlan plan = held.backupPlan();
        assertEquals("plan-" + stage, plan.backupPlanName());
        BackupRule rule = plan.rules().getFirst();
        assertEquals("rule-" + stage, rule.ruleName());
        assertEquals(stack.name(), rule.targetBackupVaultName());
        assertEquals(30, rule.lifecycle().deleteAfterDays());
        assertEquals(Map.of("stage", stage), rule.recoveryPointTags());
        assertEquals(Map.of("stage", stage, "kept", "1"), tags(held.backupPlanArn()));
    }

    private void assertReport(String name, String format, String prefix) {
        ReportPlan plan = reportPlan(name);
        assertEquals(List.of(format), plan.reportDeliveryChannel().formats());
        assertEquals("reports", plan.reportDeliveryChannel().s3BucketName());
        assertEquals(prefix, plan.reportDeliveryChannel().s3KeyPrefix());
        assertEquals("CONTROL_COMPLIANCE_REPORT", plan.reportSetting().reportTemplate());
    }

    private String plan(String stage, String more) {
        return """
                {"Resources": {
                  "Vault": {"Type": "AWS::Backup::BackupVault", "Properties": {"BackupVaultName": "%1$s"}},
                  "Selection": {"Type": "AWS::Backup::BackupSelection", "Properties": {
                    "BackupPlanId": {"Ref": "Plan"}, "BackupSelection": {
                      "SelectionName": "selection", "IamRoleArn": "arn:aws:iam::000000000000:role/%2$s",
                      "Resources": ["*"],
                      "ListOfTags": [{"ConditionType": "STRINGEQUALS", "ConditionKey": "env", "ConditionValue": "p"}],
                      "Conditions": {"StringLike": [
                        {"ConditionKey": "aws:ResourceTag/env", "ConditionValue": "p*"}]}}}},
                  "Plan": {"Type": "AWS::Backup::BackupPlan", "Properties": {
                    "BackupPlan": {"BackupPlanName": "plan-%2$s",
                      "AdvancedBackupSettings": [
                        {"ResourceType": "EC2", "BackupOptions": {"WindowsVSS": "enabled"}}],
                      "BackupPlanRule": [{"RuleName": "rule-%2$s", "TargetBackupVault": {"Ref": "Vault"},
                        "ScheduleExpression": "cron(0 5 ? * * *)", "Lifecycle": {"DeleteAfterDays": "30"},
                        "RecoveryPointTags": {"stage": "%2$s"}}]},
                    "BackupPlanTags": {"stage": "%2$s", "kept": "1"}}}%3$s},
                 "Outputs": {
                  "Plan": {"Value": {"Ref": "Plan"}}, "Selection": {"Value": {"Ref": "Selection"}},
                  "PlanArn": {"Value": {"Fn::GetAtt": ["Plan", "BackupPlanArn"]}},
                  "Version": {"Value": {"Fn::GetAtt": ["Plan", "VersionId"]}},
                  "PlanOfSelection": {"Value": {"Fn::GetAtt": ["Selection", "BackupPlanId"]}}}}"""
                .formatted(stack.name(), stage, more);
    }

    private String control(String days) {
        return """
                {"ControlName": "BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK", "ControlInputParameters": [
                  {"ParameterName": "requiredRetentionDays", "ParameterValue": "%s"}],
                 "ControlScope": {"ComplianceResourceTypes": ["RDS"], "Tags": [{"Key": "owner", "Value": "%s"}]}}"""
                .formatted(days, stack.name());
    }

    private static String audit(String framework, String format, String stage, String more) {
        return """
                {"Resources": {
                  "Framework": {"Type": "AWS::Backup::Framework", "Properties": {%1$s,
                    "FrameworkTags": [{"Key": "stage", "Value": "%2$s"}, {"Key": "kept", "Value": "1"}]}},
                  "Report": {"Type": "AWS::Backup::ReportPlan", "Properties": {
                    "ReportDeliveryChannel": {"S3BucketName": "reports", "Formats": ["%3$s"]%4$s},
                    "ReportSetting": {"ReportTemplate": "CONTROL_COMPLIANCE_REPORT",
                      "FrameworkArns": [{"Ref": "Framework"}]}}}%5$s},
                 "Outputs": {
                  "Framework": {"Value": {"Ref": "Framework"}}, "Report": {"Value": {"Ref": "Report"}},
                  "Status": {"Value": {"Fn::GetAtt": ["Framework", "FrameworkStatus"]}},
                  "CreationTime": {"Value": {"Fn::GetAtt": ["Framework", "CreationTime"]}}}}"""
                .formatted(framework, stage, format,
                        "JSON".equals(format) ? ", \"S3KeyPrefix\": \"reports\"" : "", more);
    }

    private GetBackupPlanResponse held(String id) {
        return backup().getBackupPlan(request -> request.backupPlanId(id));
    }

    private BackupSelection selection(String plan, String id) {
        return backup().getBackupSelection(request -> request.backupPlanId(plan).selectionId(id)).backupSelection();
    }

    private DescribeFrameworkResponse framework(String name) {
        return backup().describeFramework(request -> request.frameworkName(name));
    }

    private List<String> retention(String name) {
        return framework(name).frameworkControls().getFirst().controlInputParameters().stream()
                .map(parameter -> parameter.parameterValue()).toList();
    }

    private ReportPlan reportPlan(String name) {
        return backup().describeReportPlan(request -> request.reportPlanName(name)).reportPlan();
    }

    private Map<String, String> tags(String arn) {
        return StackTags.others(backup().listTags(request -> request.resourceArn(arn)).tags());
    }

    private BackupClient backup() {
        return stack.client(BackupClient.builder());
    }
}
