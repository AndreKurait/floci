package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A user pool's log delivery, an ECR pull time exclusion, a policy store's alias and a logically air-gapped backup
 * vault that stacks make.
 */
@QuarkusTest
class CloudFormationSmallSettingsIntegrationTest {

    private static final String ACCOUNT = "639485271604";
    private static final String REGION = Region.US_EAST_1.id();
    private static final String TOPIC = "arn:aws:sns:us-east-1:" + ACCOUNT + ":done";

    @Inject
    CognitoService cognito;
    @Inject
    EcrService ecr;
    @Inject
    VerifiedPermissionsService verifiedPermissions;
    @Inject
    BackupService backup;

    private final String stack = "small-" + UUID.randomUUID().toString().substring(0, 8);

    @Test
    void theLogDeliveryOfAUserPoolFollowsTheTemplate() {
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, logs("ERROR", ""), "CREATE_COMPLETE");
                String pool = output(created, "Pool");
                assertEquals(pool, output(created, "Ref"));
                assertEquals(pool, output(created, "Id"));
                assertEquals(List.of("ERROR"), logLevels(pool));

                CfnStackWaits.updateStack(cfn, stack, logs("INFO", failingResourceAfter("Settings")),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(List.of("ERROR"), logLevels(pool));
                CfnStackWaits.updateStack(cfn, stack, logs("INFO", ""), "UPDATE_COMPLETE");
                assertEquals(List.of("INFO"), logLevels(pool));

                CfnStackWaits.updateStack(cfn, stack, """
                        {"Resources": {"Pool": {"Type": "AWS::Cognito::UserPool"}}}""", "UPDATE_COMPLETE");
                assertEquals(List.of(), logLevels(pool));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void anExcludedPrincipalIsTheStacksOnlyWhereItWasNotExcludedBefore() {
        String principal = "arn:aws:iam::" + ACCOUNT + ":role/" + stack;
        String template = """
                {"Resources": {"Settings": {"Type": "AWS::ECR::PullTimeUpdateExclusion",
                  "Properties": {"PrincipalArn": "%s"}}}}""".formatted(principal);
        try (CloudFormationClient cfn = cfn()) {
            inAccount(() -> ecr.registerPullTimeUpdateExclusion(principal, REGION));
            CfnStackWaits.createStack(cfn, stack, template, "ROLLBACK_COMPLETE");
            CfnStackWaits.deleteStack(cfn, stack);
            assertEquals(List.of(principal), excluded());

            inAccount(() -> ecr.deregisterPullTimeUpdateExclusion(principal, REGION));
            CfnStackWaits.createStack(cfn, stack, template, "CREATE_COMPLETE");
            assertEquals(List.of(principal), excluded());
            CfnStackWaits.deleteStack(cfn, stack);
            assertEquals(List.of(), excluded());
        }
    }

    @Test
    void anAliasIsMadeOnceAndItsNameIsFreeAfterTheStack() {
        String name = "policy-store-alias/" + stack;
        String second = stack + "-2";
        try (CloudFormationClient cfn = cfn()) {
            Stack created = CfnStackWaits.createStack(cfn, stack, alias(name), "CREATE_COMPLETE");
            assertEquals(output(created, "Store"), target(name));
            assertEquals(name, output(created, "Ref"));

            CfnStackWaits.createStack(cfn, second, alias(name), "ROLLBACK_COMPLETE");
            CfnStackWaits.deleteStack(cfn, second);
            assertEquals(output(created, "Store"), target(name));

            // The changed store is read again for the alias, which it leaves as it is.
            CfnStackWaits.updateStack(cfn, stack, alias(name).replace("\"OFF\"}",
                    "\"OFF\"}, \"Description\": \"changed\"").replace("}}}},", "}}}"
                    + failingResourceAfter("Settings") + "},"), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(output(created, "Store"), target(name));

            CfnStackWaits.updateStack(cfn, stack, alias(name + "-new"), "UPDATE_COMPLETE");
            assertThrows(AwsException.class, () -> target(name));
            assertEquals(output(created, "Store"), target(name + "-new"));
            CfnStackWaits.deleteStack(cfn, stack);

            CfnStackWaits.createStack(cfn, second, alias(name + "-new"), "CREATE_COMPLETE");
            CfnStackWaits.deleteStack(cfn, second);
        }
    }

    @Test
    void anAirGappedVaultFollowsTheTemplate() {
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, vault("one", policy("backup:StartCopyJob"), ""),
                        "CREATE_COMPLETE");
                assertEquals(output(created, "Arn"), output(created, "Ref"));
                assertEquals("LOGICALLY_AIR_GAPPED_BACKUP_VAULT", output(created, "Type"));
                assertVault("one", "backup:StartCopyJob");

                CfnStackWaits.updateStack(cfn, stack, vault("two", policy("backup:StartRestoreJob"),
                        failingResourceAfter("Settings")), "UPDATE_ROLLBACK_COMPLETE");
                assertVault("one", "backup:StartCopyJob");
                CfnStackWaits.updateStack(cfn, stack, vault("two", policy("backup:StartRestoreJob"), ""),
                        "UPDATE_COMPLETE");
                assertVault("two", "backup:StartRestoreJob");

                CfnStackWaits.updateStack(cfn, stack, vault("two", "", ""), "UPDATE_COMPLETE");
                assertThrows(AwsException.class,
                        () -> callIn(() -> backup.getBackupVaultAccessPolicy(stack, REGION)));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertThrows(AwsException.class, () -> callIn(() -> backup.describeBackupVault(stack, REGION)));
        }
    }

    private void assertVault(String step, String action) {
        BackupVault held = callIn(() -> backup.describeBackupVault(stack, REGION));
        assertEquals(7, held.getMinRetentionDays());
        assertEquals(30, held.getMaxRetentionDays());
        assertEquals(Map.of("Step", step), StackTags.others(held.getTags()));
        assertThat(callIn(() -> backup.getBackupVaultAccessPolicy(stack, REGION)), containsString(action));
        assertEquals(TOPIC, callIn(() -> backup.getBackupVaultNotifications(stack, REGION)).getSnsTopicArn());
    }

    private List<Object> logLevels(String pool) {
        return callIn(() -> cognito.getLogDeliveryConfiguration(pool)).getLogConfigurations().stream()
                .map(each -> each.get("LogLevel")).toList();
    }

    private List<String> excluded() {
        return callIn(() -> ecr.listPullTimeUpdateExclusions(null, null, REGION)).items();
    }

    private String target(String alias) {
        return callIn(() -> verifiedPermissions.getAlias(alias, REGION)).policyStoreId();
    }

    private static void inAccount(Runnable work) {
        RequestScopes.runAs(ACCOUNT, REGION, work);
    }

    private static <T> T callIn(Supplier<T> read) {
        return RequestScopes.callAs(ACCOUNT, REGION, read::get);
    }

    private static CloudFormationClient cfn() {
        return AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    private static String logs(String level, String more) {
        return """
                {"Resources": {"Pool": {"Type": "AWS::Cognito::UserPool"},
                  "Settings": {"Type": "AWS::Cognito::LogDeliveryConfiguration", "Properties": {
                    "UserPoolId": {"Ref": "Pool"}, "LogConfigurations": [{"EventSource": "userNotification",
                      "LogLevel": "%s", "CloudWatchLogsConfiguration": {
                        "LogGroupArn": "arn:aws:logs:us-east-1:%s:log-group:pool"}}]}}%s},
                 "Outputs": {"Pool": {"Value": {"Ref": "Pool"}}, "Ref": {"Value": {"Ref": "Settings"}},
                  "Id": {"Value": {"Fn::GetAtt": ["Settings", "Id"]}}}}""".formatted(level, ACCOUNT, more);
    }

    private static String alias(String name) {
        return """
                {"Resources": {"Store": {"Type": "AWS::VerifiedPermissions::PolicyStore",
                    "Properties": {"ValidationSettings": {"Mode": "OFF"}}},
                  "Settings": {"Type": "AWS::VerifiedPermissions::PolicyStoreAlias", "Properties": {
                    "AliasName": "%s", "PolicyStoreId": {"Fn::GetAtt": ["Store", "PolicyStoreId"]}}}},
                 "Outputs": {"Store": {"Value": {"Fn::GetAtt": ["Store", "PolicyStoreId"]}},
                  "Ref": {"Value": {"Ref": "Settings"}}}}""".formatted(name);
    }

    private static String policy(String action) {
        return """
                "AccessPolicy": {"Version": "2012-10-17", "Statement": [{"Effect": "Deny", "Principal": "*",
                  "Action": "%s", "Resource": "*"}]},""".formatted(action);
    }

    private String vault(String step, String policy, String more) {
        return """
                {"Resources": {"Settings": {"Type": "AWS::Backup::LogicallyAirGappedBackupVault", "Properties": {%s
                    "BackupVaultName": "%s", "MinRetentionDays": 7, "MaxRetentionDays": 30,
                    "BackupVaultTags": {"Step": "%s"},
                    "Notifications": {"SNSTopicArn": "%s", "BackupVaultEvents": ["BACKUP_JOB_COMPLETED"]}}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Settings"}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Settings", "BackupVaultArn"]}},
                  "Type": {"Value": {"Fn::GetAtt": ["Settings", "VaultType"]}}}}"""
                .formatted(policy, stack, step, TOPIC, more);
    }
}
