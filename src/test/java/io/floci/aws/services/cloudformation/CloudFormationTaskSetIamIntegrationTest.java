package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A stack changes a task set and an air-gapped vault's policy only for who may change that one. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationTaskSetIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";

    @Inject
    EcsService ecs;

    @Test
    void aTaskSetIsScaledAndTaggedOnlyByWhoMayDoItToThatOne() {
        String name = "sets-" + suffix;
        deploy("CreateStack", root, taskSet(name, ""), "CREATE_COMPLETE");
        String arn = RequestScopes.callAs(account, REGION, () -> ecs.describeTaskSets(name, name, List.of(), REGION))
                .getFirst().getTaskSetArn();
        String service = "arn:aws:ecs:us-east-1:" + account + ":service/" + name + "/" + name;

        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "ecs:UpdateTaskSet", service)),
                taskSet(name, ", \"Scale\": {\"Unit\": \"PERCENT\", \"Value\": 50}"), "ecs:UpdateTaskSet");
        String tagged = taskSet(name, ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]");
        assertUpdateRefused(caller(STACKS_ONLY, allow("ecs:UpdateTaskSet"),
                statement("Allow", "ecs:TagResource", service)), tagged, "ecs:TagResource");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("ecs:UpdateTaskSet"),
                statement("Allow", "ecs:TagResource", arn)), tagged, "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("ecs:UpdateTaskSet"),
                statement("Allow", "ecs:UntagResource", service)), taskSet(name, ""), "ecs:UntagResource");
        deleteStack(root);
    }

    /** The tasks of a set run with the roles of its task definition, so who makes the set passes them. */
    @Test
    void aTaskSetIsMadeOnlyByWhoMayPassTheRolesOfItsTasks() {
        String name = "passed-" + suffix;
        String role = EnforcementFixtures.createRole(cleanup, port(), account, "/", name,
                TRUST_EC2.replace("ec2.", "ecs-tasks."), policyOf(allow("s3:GetObject")));
        String with = taskSet(name, "").replace("\"ContainerDefinitions\"",
                "\"TaskRoleArn\": \"" + role + "\", \"ContainerDefinitions\"");
        deploy("CreateStack", root, with.replaceFirst("(?s),\\s*\"Resource\": .*", "}}"), "CREATE_COMPLETE");

        assertUpdateRefused(caller(STACKS_ONLY, allow("ecs:*")), with, "iam:PassRole on resource: " + role);
        deploy("UpdateStack", caller(STACKS_ONLY, allow("ecs:*"), statement("Allow", "iam:PassRole", role)), with,
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aVaultGetsAPolicyOnlyFromWhoMayGiveItOne() {
        String vault = "arn:aws:backup:us-east-1:" + account + ":backup-vault:v-" + suffix;
        String create = statement("Allow", "backup:CreateLogicallyAirGappedBackupVault", vault);
        assertCreateRefused(caller(STACKS_ONLY, create), vault(policy("backup:StartCopyJob")),
                "backup:PutBackupVaultAccessPolicy", vault);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, create), vault(""), "CREATE_COMPLETE");

        Map<String, String> other = caller(STACKS_ONLY, allow("backup:PutBackupVaultNotifications"),
                allow("backup:DeleteBackupVaultAccessPolicy"));
        assertUpdateRefused(other, vault(policy("backup:StartCopyJob")), "backup:PutBackupVaultAccessPolicy");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "backup:PutBackupVaultAccessPolicy", vault)),
                vault(policy("backup:StartCopyJob")), "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("backup:PutBackupVaultNotifications")), vault(""),
                "backup:");
        deploy("UpdateStack", other, vault(""), "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "backup:DeleteBackupVault", vault)));
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private static String taskSet(String name, String more) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::ECS::Cluster", "Properties": {"ClusterName": "%1$s"}},
                  "Task": {"Type": "AWS::ECS::TaskDefinition", "Properties": {"Family": "%1$s",
                    "ContainerDefinitions": [{"Name": "app", "Image": "busybox", "Memory": 64}]}},
                  "Service": {"Type": "AWS::ECS::Service", "Properties": {"ServiceName": "%1$s",
                    "Cluster": {"Ref": "Cluster"}, "TaskDefinition": {"Ref": "Task"},
                    "DesiredCount": 0, "DeploymentController": {"Type": "EXTERNAL"}}},
                  "Resource": {"Type": "AWS::ECS::TaskSet", "Properties": {"Cluster": "%1$s",
                    "Service": {"Ref": "Service"}, "TaskDefinition": {"Ref": "Task"}%2$s}}}}""".formatted(name, more);
    }

    private static String policy(String action) {
        return """
                , "AccessPolicy": {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Principal": "*",
                  "Action": "%s", "Resource": "*"}]}""".formatted(action);
    }

    private String vault(String more) {
        return resource("AWS::Backup::LogicallyAirGappedBackupVault", """
                "BackupVaultName": "v-%s", "MinRetentionDays": 7, "MaxRetentionDays": 30%s"""
                .formatted(suffix, more));
    }
}
