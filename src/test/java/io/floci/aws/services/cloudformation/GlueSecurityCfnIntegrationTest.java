package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.DataCatalogEncryptionSettings;
import software.amazon.awssdk.services.glue.model.GetCustomEntityTypeResponse;
import software.amazon.awssdk.services.glue.model.GetDataQualityRulesetResponse;
import software.amazon.awssdk.services.glue.model.SecurityConfiguration;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What guards and checks the data of Glue, in an account of its own, as an account has one set of catalog settings. */
@QuarkusTest
class GlueSecurityCfnIntegrationTest {

    private final String account = TestAccounts.randomId();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-glue-security", account);

    @Test
    void theFourAreMadeChangedReplacedAndRemovedWithTheStack() {
        String none = mode();
        Stack created = stack.create(template("old", ""));
        String key = output(created, "Key");
        assertEquals(account, output(created, "Settings"));
        assertEquals("old-security", output(created, "Security"));
        assertEquals("rules", output(created, "Rules"));
        assertEquals("ticket", output(created, "Pattern"));
        assertHeld("old", key);

        stack.update(template("new", CfnStackWaits.failingResourceAfter("Pattern")), "UPDATE_ROLLBACK_COMPLETE");
        assertHeld("old", key);

        Stack updated = stack.update(template("new", ""), "UPDATE_COMPLETE");
        assertEquals("new-security", output(updated, "Security"));
        assertHeld("new", key);

        stack.delete();
        assertEquals("DISABLED", none);
        assertEquals(none, mode());
        assertEquals(List.of(), glue().getSecurityConfigurations(request -> { }).securityConfigurations());
        assertEquals(List.of(), glue().listCustomEntityTypes(request -> { }).customEntityTypes());
        AwsSdkErrors.assertAwsError("EntityNotFoundException", 400,
                () -> glue().getDataQualityRuleset(request -> request.name("rules")));
    }

    private void assertHeld(String stage, String key) {
        DataCatalogEncryptionSettings settings = settings();
        assertEquals("SSE-KMS", settings.encryptionAtRest().catalogEncryptionModeAsString());
        assertEquals(key, settings.encryptionAtRest().sseAwsKmsKeyId());
        assertEquals("new".equals(stage), settings.connectionPasswordEncryption().returnConnectionPasswordEncrypted());
        assertEquals("new".equals(stage) ? key : null, settings.connectionPasswordEncryption().awsKmsKeyId());
        List<SecurityConfiguration> configurations =
                glue().getSecurityConfigurations(request -> { }).securityConfigurations();
        assertEquals(List.of(stage + "-security"), configurations.stream().map(SecurityConfiguration::name).toList());
        assertEquals("SSE-S3", configurations.getFirst().encryptionConfiguration().s3Encryption().getFirst()
                .s3EncryptionModeAsString());
        GetDataQualityRulesetResponse rules = glue().getDataQualityRuleset(request -> request.name("rules"));
        assertEquals(stage, rules.description());
        assertEquals("days", rules.targetTable().tableName());
        assertEquals(Map.of("stage", stage), tags("dataQualityRuleset/rules"));
        GetCustomEntityTypeResponse pattern = glue().getCustomEntityType(request -> request.name("ticket"));
        assertEquals(stage + "-[0-9]+", pattern.regexString());
        assertEquals(List.of("ticket"), pattern.contextWords());
        assertEquals(Map.of("stage", stage), tags("customEntityType/ticket"));
    }

    private Map<String, String> tags(String resource) {
        String arn = "arn:aws:glue:us-east-1:" + account + ":" + resource;
        return glue().getTags(request -> request.resourceArn(arn)).tags();
    }

    private GlueClient glue() {
        return stack.client(GlueClient.builder());
    }

    private String mode() {
        return settings().encryptionAtRest().catalogEncryptionModeAsString();
    }

    private DataCatalogEncryptionSettings settings() {
        return glue().getDataCatalogEncryptionSettings(request -> { }).dataCatalogEncryptionSettings();
    }

    private static String template(String stage, String more) {
        return """
                {"Resources": {
                  "Key": {"Type": "AWS::KMS::Key", "Properties": {}},
                  "Settings": {"Type": "AWS::Glue::DataCatalogEncryptionSettings", "Properties": {
                    "CatalogId": {"Ref": "AWS::AccountId"}, "DataCatalogEncryptionSettings": {
                      "EncryptionAtRest": {"CatalogEncryptionMode": "SSE-KMS", "SseAwsKmsKeyId": {"Ref": "Key"}}%2$s}}},
                  "Security": {"Type": "AWS::Glue::SecurityConfiguration", "Properties": {"Name": "%1$s-security",
                    "EncryptionConfiguration": {"S3Encryptions": [{"S3EncryptionMode": "SSE-S3"}]}}},
                  "Rules": {"Type": "AWS::Glue::DataQualityRuleset", "Properties": {"Name": "rules",
                    "Description": "%1$s", "Ruleset": "Rules = [ RowCount > 0 ]", "Tags": {"stage": "%1$s"},
                    "TargetTable": {"DatabaseName": "sales", "TableName": "days"}}},
                  "Pattern": {"Type": "AWS::Glue::CustomEntityType", "Properties": {"Name": "ticket",
                    "RegexString": "%1$s-[0-9]+", "ContextWords": ["ticket"], "Tags": {"stage": "%1$s"}}}%3$s},
                 "Outputs": {
                  "Key": {"Value": {"Ref": "Key"}}, "Settings": {"Value": {"Ref": "Settings"}},
                  "Security": {"Value": {"Ref": "Security"}}, "Rules": {"Value": {"Ref": "Rules"}},
                  "Pattern": {"Value": {"Ref": "Pattern"}}}}
                """.formatted(stage, "new".equals(stage) ? """
                , "ConnectionPasswordEncryption": {"ReturnConnectionPasswordEncrypted": true,
                  "KmsKeyId": {"Ref": "Key"}}""" : "", more);
    }
}
