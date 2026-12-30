package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failed update of an {@code AWS::SecretsManager::SecretTargetAttachment} leaves behind, read back
 * through the AWS SDK's GetSecretValue: a later resource fails the update after the attachment pointed
 * the secret at another database, and the rollback gives the secret the connection data of the first one.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class SecretTargetAttachmentRollbackCfnIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-attachment-rollback");

    // Catches: an attachment whose update pointed the secret at another database left that database's
    // host, port and identifier in the secret after the rollback, so the application connected to a
    // database the stack had given back, with the credentials of the first.
    @Test
    void aLaterFailureGivesTheSecretTheConnectionDataOfThePreviousTarget() throws Exception {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        Stack created = stack.create(template("DbOne", false, ""));
        String secretArn = output(created, "SecretArn");
        JsonNode before = secretJson(secrets, secretArn);
        assertEquals(output(created, "DbOneId"), before.path("dbInstanceIdentifier").asString());

        stack.update(template("DbTwo", true, CfnStackWaits.failingResourceAfter("Attachment")),
                "UPDATE_ROLLBACK_COMPLETE");

        JsonNode after = secretJson(secrets, secretArn);
        assertEquals(before.path("dbInstanceIdentifier").asString(), after.path("dbInstanceIdentifier").asString());
        assertEquals(before.path("host").asString(), after.path("host").asString());
        assertEquals(before.path("port").asInt(), after.path("port").asInt());
        assertEquals("admin", after.path("username").asString());
        assertEquals("initial-password", after.path("password").asString());
    }

    // Catches: an attachment that a failed update had moved to another secret was refused on its way back to one
    // that has no password now, which a new attachment needs, and the stack ended in UPDATE_ROLLBACK_FAILED.
    @Test
    void aLaterFailureAttachesTheFormerSecretAgainThatLacksItsPassword() throws Exception {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        Stack created = stack.create(twoSecrets("First", ""));
        String first = output(created, "FirstArn");
        ObjectNode value = (ObjectNode) secretJson(secrets, first);
        value.remove("password");
        secrets.putSecretValue(request -> request.secretId(first).secretString(value.toString()));

        stack.update(twoSecrets("Second", CfnStackWaits.failingResourceAfter("Attachment")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(value.has("host"));
        assertEquals(value, secretJson(secrets, first));
        assertFalse(secretJson(secrets, output(created, "SecondArn")).has("host"));
    }

    private static JsonNode secretJson(SecretsManagerClient secrets, String secretArn) throws Exception {
        return MAPPER.readTree(secrets.getSecretValue(request -> request.secretId(secretArn)).secretString());
    }

    private static String database(String logicalId) {
        return """
                "%s": {
                  "Type": "AWS::RDS::DBInstance",
                  "Properties": {
                    "Engine": "postgres",
                    "MasterUsername": "dbadmin",
                    "MasterUserPassword": "database-password",
                    "DBName": "appdb",
                    "DBInstanceClass": "db.t3.micro",
                    "AllocatedStorage": 20
                  }
                }""".formatted(logicalId);
    }

    private static String secret(String logicalId) {
        return """
                "%s": {
                  "Type": "AWS::SecretsManager::Secret",
                  "Properties": {
                    "SecretString": "{\\"username\\":\\"admin\\",\\"password\\":\\"initial-password\\"}"
                  }
                }""".formatted(logicalId);
    }

    private static String twoSecrets(String attached, String failing) {
        return """
                {
                  "Resources": {
                    %s,
                    %s,
                    %s,
                    "Attachment": {
                      "Type": "AWS::SecretsManager::SecretTargetAttachment",
                      "Properties": {
                        "SecretId": {"Ref": "%s"},
                        "TargetType": "AWS::RDS::DBInstance",
                        "TargetId": {"Ref": "DbOne"}
                      }
                    }%s
                  },
                  "Outputs": {
                    "FirstArn": {"Value": {"Ref": "First"}},
                    "SecondArn": {"Value": {"Ref": "Second"}}
                  }
                }
                """.formatted(secret("First"), secret("Second"), database("DbOne"), attached, failing);
    }

    private static String template(String target, boolean withSecondDatabase, String failing) {
        return """
                {
                  "Resources": {
                    "Secret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "Properties": {
                        "SecretString": "{\\"username\\":\\"admin\\",\\"password\\":\\"initial-password\\"}"
                      }
                    },
                    %s%s,
                    "Attachment": {
                      "Type": "AWS::SecretsManager::SecretTargetAttachment",
                      "Properties": {
                        "SecretId": {"Ref": "Secret"},
                        "TargetType": "AWS::RDS::DBInstance",
                        "TargetId": {"Ref": "%s"}
                      }
                    }%s
                  },
                  "Outputs": {
                    "SecretArn": {"Value": {"Ref": "Secret"}},
                    "DbOneId": {"Value": {"Ref": "DbOne"}}
                  }
                }
                """.formatted(database("DbOne"), withSecondDatabase ? ",\n" + database("DbTwo") : "", target, failing);
    }
}
