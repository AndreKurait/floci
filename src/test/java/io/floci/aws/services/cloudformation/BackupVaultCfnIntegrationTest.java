package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Provisions a locked vault with an access policy and notifications and updates them, and two
 * {@code AWS::Backup::BackupVault} resources through a CloudFormation stack, one
 * named with a KMS key and tags and one with no properties at all. Asserts that {@code Ref} and
 * {@code Fn::GetAtt BackupVaultName} are the name and {@code Fn::GetAtt BackupVaultArn} the ARN
 * {@code DescribeBackupVault} serves, that an update changes tags on the same vault, and that
 * deleting the stack removes both vaults.
 */
@QuarkusTest
class BackupVaultCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/cloudformation/aws4_request";
    private static final String BACKUP_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/backup/aws4_request";
    private static final String STACK = "backup-vault-cfn-it";
    private static final String NAMED = "backup-vault-cfn-it-named";
    private static final String SETTINGS_STACK = "backup-vault-settings-cfn-it";
    private static final String SETTINGS_VAULT = "backup-vault-settings-cfn-it-vault";
    private static final String DROP_STACK = "backup-vault-drop-cfn-it";
    private static final String DROP_VAULT = "backup-vault-drop-cfn-it-vault";
    private static final String LOCK_STACK = "backup-vault-lock-cfn-it";
    private static final String LOCK_VAULT = "backup-vault-lock-cfn-it-vault";
    private static final String KEPT_STACK = "backup-vault-kept-cfn-it";
    private static final String KEPT_VAULT = "backup-vault-kept-cfn-it-vault";
    private static final String ROLLBACK_STACK = "backup-vault-rollback-cfn-it";
    private static final String ROLLBACK_VAULT = "backup-vault-rollback-cfn-it-vault";
    private static final String REPLACED_STACK = "backup-vault-replaced-cfn-it";
    private static final String KMS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/kms/aws4_request";
    private static final String KEY_ALIAS = "alias/backup-vault-cfn-it";

    private static final String TEMPLATE = """
        {
          "Parameters": {"TagValue": {"Type": "String"}},
          "Resources": {
            "Named": {
              "Type": "AWS::Backup::BackupVault",
              "Properties": {
                "BackupVaultName": "%s",
                "EncryptionKeyArn": "%s",
                "BackupVaultTags": {"stack": {"Ref": "TagValue"}, "team": "core"}
              }
            },
            "Unnamed": {"Type": "AWS::Backup::BackupVault"}
          },
          "Outputs": {
            "NamedRef": {"Value": {"Ref": "Named"}},
            "NamedName": {"Value": {"Fn::GetAtt": ["Named", "BackupVaultName"]}},
            "NamedArn": {"Value": {"Fn::GetAtt": ["Named", "BackupVaultArn"]}},
            "UnnamedRef": {"Value": {"Ref": "Unnamed"}}
          }
        }
        """.formatted(NAMED, KEY_ALIAS);

    private static final String SETTINGS_TEMPLATE = """
        {
          "Parameters": {
            "Topic": {"Type": "String"},
            "Sid": {"Type": "String"}
          },
          "Resources": {
            "Vault": {
              "Type": "AWS::Backup::BackupVault",
              "Properties": {
                "BackupVaultName": "%s",
                "AccessPolicy": {
                  "Version": "2012-10-17",
                  "Statement": [{
                    "Sid": {"Ref": "Sid"},
                    "Effect": "Deny",
                    "Principal": "*",
                    "Action": "backup:DeleteRecoveryPoint",
                    "Resource": "*"
                  }]
                },
                "Notifications": {
                  "SNSTopicArn": {"Ref": "Topic"},
                  "BackupVaultEvents": ["BACKUP_JOB_FAILED", "RESTORE_JOB_COMPLETED"]
                },
                "LockConfiguration": {"MinRetentionDays": 7, "MaxRetentionDays": 90}
              }
            }
          }
        }
        """.formatted(SETTINGS_VAULT);

    @Test
    void aVaultsAccessPolicyNotificationsAndLockAreAppliedAndUpdated() {
        String topic = "arn:aws:sns:us-east-1:000000000000:vault-alerts";
        String otherTopic = "arn:aws:sns:us-east-1:000000000000:other-alerts";
        cloudFormation(SETTINGS_STACK, SETTINGS_TEMPLATE, "CreateStack", Map.of("Topic", topic, "Sid", "First"));
        describeStack(SETTINGS_STACK, "CREATE_COMPLETE");

        describeVault(SETTINGS_VAULT)
            .statusCode(200)
            .body("Locked", equalTo(true))
            .body("MinRetentionDays", equalTo(7))
            .body("MaxRetentionDays", equalTo(90));
        vaultSetting(SETTINGS_VAULT, "access-policy").statusCode(200).body("Policy", containsString("First"));
        vaultSetting(SETTINGS_VAULT, "notification-configuration")
            .statusCode(200)
            .body("SNSTopicArn", equalTo(topic))
            .body("BackupVaultEvents", containsInAnyOrder("BACKUP_JOB_FAILED", "RESTORE_JOB_COMPLETED"));

        cloudFormation(SETTINGS_STACK, SETTINGS_TEMPLATE, "UpdateStack", Map.of("Topic", otherTopic, "Sid", "Second"));
        describeStack(SETTINGS_STACK, "UPDATE_COMPLETE");

        vaultSetting(SETTINGS_VAULT, "access-policy").statusCode(200)
            .body("Policy", containsString("Second"))
            .body("Policy", not(containsString("First")));
        vaultSetting(SETTINGS_VAULT, "notification-configuration").statusCode(200).body("SNSTopicArn", equalTo(otherTopic));
        describeVault(SETTINGS_VAULT).statusCode(200).body("Locked", equalTo(true));

        cloudFormation(SETTINGS_STACK, SETTINGS_TEMPLATE, "DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(SETTINGS_STACK);
        describeVault(SETTINGS_VAULT).statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aPolicyTheUpdateRemovesIsDeletedAndOneTheStackNeverDeclaredStays() {
        String declared = ", \"AccessPolicy\": {\"Version\": \"2012-10-17\", \"Statement\": [{\"Sid\": \"Keep\","
                + " \"Effect\": \"Deny\", \"Principal\": \"*\", \"Action\": \"backup:DeleteRecoveryPoint\","
                + " \"Resource\": \"*\"}]}";
        cloudFormation(DROP_STACK, vaultTemplate(DROP_VAULT, declared), "CreateStack", Map.of("Tag", "one"));
        describeStack(DROP_STACK, "CREATE_COMPLETE");
        vaultSetting(DROP_VAULT, "access-policy").statusCode(200).body("Policy", containsString("Keep"));

        cloudFormation(DROP_STACK, vaultTemplate(DROP_VAULT, ""), "UpdateStack", Map.of("Tag", "two"));
        describeStack(DROP_STACK, "UPDATE_COMPLETE");
        vaultSetting(DROP_VAULT, "access-policy").statusCode(400).body("__type", equalTo("ResourceNotFoundException"));

        cloudFormation(KEPT_STACK, vaultTemplate(KEPT_VAULT, ""), "CreateStack", Map.of("Tag", "one"));
        describeStack(KEPT_STACK, "CREATE_COMPLETE");
        given().header("Authorization", BACKUP_AUTH).contentType("application/json")
            .body(Map.of("Policy", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"Outside\","
                + "\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"backup:DeleteRecoveryPoint\","
                + "\"Resource\":\"*\"}]}"))
        .when().put("/backup-vaults/" + KEPT_VAULT + "/access-policy").then().statusCode(204);
        cloudFormation(KEPT_STACK, vaultTemplate(KEPT_VAULT, ""), "UpdateStack", Map.of("Tag", "two"));
        describeStack(KEPT_STACK, "UPDATE_COMPLETE");
        vaultSetting(KEPT_VAULT, "access-policy").statusCode(200).body("Policy", containsString("Outside"));

        cloudFormation(DROP_STACK, vaultTemplate(DROP_VAULT, ""), "DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(DROP_STACK);
        cloudFormation(KEPT_STACK, vaultTemplate(KEPT_VAULT, ""), "DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(KEPT_STACK);
    }

    @Test
    void theLockAndTheNotificationsAnUpdateRemovesAreDeletedOrPutBackWhenItFails() {
        String declared = ", \"LockConfiguration\": {\"MinRetentionDays\": 7, \"ChangeableForDays\": 3},"
                + " \"Notifications\": {\"SNSTopicArn\": \"arn:aws:sns:us-east-1:000000000000:vault-alerts\","
                + " \"BackupVaultEvents\": [\"BACKUP_JOB_FAILED\"]}";
        cloudFormation(LOCK_STACK, vaultTemplate(LOCK_VAULT, declared), "CreateStack", Map.of("Tag", "one"));
        describeStack(LOCK_STACK, "CREATE_COMPLETE");
        describeVault(LOCK_VAULT).statusCode(200).body("LockDate", notNullValue());

        cloudFormation(LOCK_STACK, vaultTemplate(LOCK_VAULT, "", CfnStackWaits.failingResourceAfter("Vault")),
            "UpdateStack", Map.of("Tag", "two"));
        describeStack(LOCK_STACK, "UPDATE_ROLLBACK_COMPLETE");
        describeVault(LOCK_VAULT).statusCode(200)
            .body("Locked", equalTo(true))
            .body("MinRetentionDays", equalTo(7))
            .body("LockDate", notNullValue());
        vaultSetting(LOCK_VAULT, "notification-configuration").statusCode(200)
            .body("BackupVaultEvents", containsInAnyOrder("BACKUP_JOB_FAILED"));

        cloudFormation(LOCK_STACK, vaultTemplate(LOCK_VAULT, ""), "UpdateStack", Map.of("Tag", "two"));
        describeStack(LOCK_STACK, "UPDATE_COMPLETE");
        describeVault(LOCK_VAULT).statusCode(200)
            .body("Locked", equalTo(false))
            .body("MinRetentionDays", nullValue())
            .body("LockDate", nullValue());
        vaultSetting(LOCK_VAULT, "notification-configuration").statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));

        cloudFormation(LOCK_STACK, vaultTemplate(LOCK_VAULT, ""), "DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(LOCK_STACK);
    }

    @Test
    void aFailedUpdatePutsBackTheVaultsPolicyAndTags() {
        cloudFormation(ROLLBACK_STACK, rollbackTemplate("Before", ""), "CreateStack", Map.of("Tag", "one"));
        describeStack(ROLLBACK_STACK, "CREATE_COMPLETE");

        cloudFormation(ROLLBACK_STACK, rollbackTemplate("After", CfnStackWaits.failingResourceAfter("Vault")),
            "UpdateStack", Map.of("Tag", "two"));
        describeStack(ROLLBACK_STACK, "UPDATE_ROLLBACK_COMPLETE");

        vaultSetting(ROLLBACK_VAULT, "access-policy").statusCode(200)
            .body("Policy", containsString("Before"))
            .body("Policy", not(containsString("After")));
        describeVault(ROLLBACK_VAULT).statusCode(200).body("Tags.version", equalTo("one"));

        cloudFormation(ROLLBACK_STACK, rollbackTemplate("Before", ""), "DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(ROLLBACK_STACK);
    }

    @Test
    void anotherNameReplacesTheVaultAndAFailedUpdateKeepsTheOldOne() {
        cloudFormation(REPLACED_STACK, replacedTemplate("one", "", ""), "CreateStack", Map.of());
        describeStack(REPLACED_STACK, "CREATE_COMPLETE");

        cloudFormation(REPLACED_STACK, replacedTemplate("two", "", ""), "UpdateStack", Map.of());
        describeStack(REPLACED_STACK, "UPDATE_COMPLETE");
        describeVault(REPLACED_STACK + "-one").statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        describeVault(REPLACED_STACK + "-two").statusCode(200).body("MinRetentionDays", equalTo(7));
        vaultSetting(REPLACED_STACK + "-two", "access-policy").statusCode(200).body("Policy", containsString("two"));

        cloudFormation(REPLACED_STACK, replacedTemplate("three", "", CfnStackWaits.failingResourceAfter("Vault")),
            "UpdateStack", Map.of());
        describeStack(REPLACED_STACK, "UPDATE_ROLLBACK_COMPLETE");
        describeVault(REPLACED_STACK + "-three").statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        vaultSetting(REPLACED_STACK + "-two", "access-policy").statusCode(200).body("Policy", containsString("two"));

        cloudFormation(REPLACED_STACK, replacedTemplate("four", "\"UpdateReplacePolicy\": \"Retain\",", ""),
            "UpdateStack", Map.of());
        describeStack(REPLACED_STACK, "UPDATE_COMPLETE");
        cloudFormation(REPLACED_STACK, "", "DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(REPLACED_STACK);
        describeVault(REPLACED_STACK + "-four").statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        describeVault(REPLACED_STACK + "-two").statusCode(200);
        given().header("Authorization", BACKUP_AUTH)
        .when().delete("/backup-vaults/" + REPLACED_STACK + "-two").then().statusCode(204);
    }

    private static String replacedTemplate(String name, String attributes, String more) {
        return """
            {"Resources": {"Vault": {"Type": "AWS::Backup::BackupVault", %s "Properties": {
              "BackupVaultName": "%s-%s",
              "LockConfiguration": {"MinRetentionDays": 7},
              "AccessPolicy": {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Deny",
                "Principal": "*", "Action": "backup:DeleteRecoveryPoint", "Resource": "*"}]}
            }}%s}}
            """.formatted(attributes, REPLACED_STACK, name, name, more);
    }

    @Test
    void aFailedUpdateThatCreatedTheVaultAgainDeletesItAgain() {
        cloudFormation(ROLLBACK_STACK, rollbackTemplate("Before", ""), "CreateStack", Map.of("Tag", "one"));
        describeStack(ROLLBACK_STACK, "CREATE_COMPLETE");
        given().header("Authorization", BACKUP_AUTH)
        .when().delete("/backup-vaults/" + ROLLBACK_VAULT).then().statusCode(204);
        describeVault(ROLLBACK_VAULT).statusCode(400).body("__type", equalTo("ResourceNotFoundException"));

        cloudFormation(ROLLBACK_STACK, rollbackTemplate("After", CfnStackWaits.failingResourceAfter("Vault")),
            "UpdateStack", Map.of("Tag", "two"));
        describeStack(ROLLBACK_STACK, "UPDATE_ROLLBACK_COMPLETE");

        describeVault(ROLLBACK_VAULT).statusCode(400).body("__type", equalTo("ResourceNotFoundException"));

        cloudFormation(ROLLBACK_STACK, rollbackTemplate("Before", ""), "DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(ROLLBACK_STACK);
    }

    @Test
    void createUpdateAndDeleteBackupVaults() {
        String key = EnforcementFixtures.createKmsKeyNamed(RestAssured.port, KMS_AUTH, KEY_ALIAS);
        cloudFormation("CreateStack", Map.of("TagValue", "v1"));
        String created = describeStacks("CREATE_COMPLETE");
        String namedArn = outputValue(created, "NamedArn");
        String unnamed = outputValue(created, "UnnamedRef");

        // Ref and Fn::GetAtt BackupVaultName are the name; the ARN is what the service reports.
        assertEquals(NAMED, outputValue(created, "NamedRef"));
        assertEquals(NAMED, outputValue(created, "NamedName"));
        describeVault(NAMED)
            .statusCode(200)
            .body("BackupVaultArn", equalTo(namedArn))
            .body("EncryptionKeyArn", equalTo(key))
            .body("Tags.stack", equalTo("v1"))
            .body("Tags.team", equalTo("core"));

        // A vault with no properties gets a CloudFormation-style generated name within the 50-char limit.
        describeVault(unnamed)
            .statusCode(200)
            .body("BackupVaultName", startsWith(STACK + "-Unnamed-"))
            .body("EncryptionKeyArn",
                    equalTo(EnforcementFixtures.kmsKeyArn(RestAssured.port, KMS_AUTH, "alias/aws/backup")));

        cloudFormation("UpdateStack", Map.of("TagValue", "v2"));
        String updated = describeStacks("UPDATE_COMPLETE");

        // The tag changes on the same vault; nothing is replaced.
        assertEquals(namedArn, outputValue(updated, "NamedArn"));
        assertEquals(unnamed, outputValue(updated, "UnnamedRef"));
        describeVault(NAMED)
            .statusCode(200)
            .body("Tags.stack", equalTo("v2"))
            .body("Tags.team", equalTo("core"));

        cloudFormation("DeleteStack", Map.of());
        CfnStackWaits.awaitStackDeleted(STACK);

        describeVault(NAMED).statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        describeVault(unnamed).statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    /** One vault with a tag and an access policy named {@code sid}, and the resources in {@code later}. */
    private static String rollbackTemplate(String sid, String later) {
        return """
            {
              "Parameters": {"Tag": {"Type": "String"}},
              "Resources": {
                "Vault": {
                  "Type": "AWS::Backup::BackupVault",
                  "Properties": {
                    "BackupVaultName": "%s",
                    "BackupVaultTags": {"version": {"Ref": "Tag"}},
                    "AccessPolicy": {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Deny",
                      "Principal": "*", "Action": "backup:DeleteRecoveryPoint", "Resource": "*"}]}
                  }
                }%s
              }
            }
            """.formatted(ROLLBACK_VAULT, sid, later);
    }

    /** One vault tagged from the {@code Tag} parameter, so an update always changes something, plus extra properties. */
    private static String vaultTemplate(String vault, String extraProperties) {
        return vaultTemplate(vault, extraProperties, "");
    }

    /** The same with the resources in {@code later}. */
    private static String vaultTemplate(String vault, String extraProperties, String later) {
        return """
            {
              "Parameters": {"Tag": {"Type": "String"}},
              "Resources": {
                "Vault": {
                  "Type": "AWS::Backup::BackupVault",
                  "Properties": {
                    "BackupVaultName": "%s",
                    "BackupVaultTags": {"version": {"Ref": "Tag"}}%s
                  }
                }%s
              }
            }
            """.formatted(vault, extraProperties, later);
    }

    private static void cloudFormation(String action, Map<String, String> parameters) {
        cloudFormation(STACK, TEMPLATE, action, parameters);
    }

    private static void cloudFormation(String stack, String template, String action, Map<String, String> parameters) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack);
        if (!"DeleteStack".equals(action)) {
            request.formParam("TemplateBody", template);
        }
        int index = 1;
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            request.formParam("Parameters.member." + index + ".ParameterKey", parameter.getKey());
            request.formParam("Parameters.member." + index + ".ParameterValue", parameter.getValue());
            index++;
        }
        request.when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String expectedStatus) {
        return describeStack(STACK, expectedStatus);
    }

    private static String describeStack(String stack, String expectedStatus) {
        CfnStackWaits.awaitStatus(stack, expectedStatus, CFN_AUTH);
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stack)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    /** DeleteStack runs asynchronously; a successful delete removes the stack entirely. */

    private static String outputValue(String xml, String key) {
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue").get(key);
    }

    private static ValidatableResponse vaultSetting(String name, String setting) {
        return given().header("Authorization", BACKUP_AUTH).when().get("/backup-vaults/" + name + "/" + setting).then();
    }

    private static ValidatableResponse describeVault(String name) {
        return given().header("Authorization", BACKUP_AUTH).when().get("/backup-vaults/" + name).then();
    }
}
