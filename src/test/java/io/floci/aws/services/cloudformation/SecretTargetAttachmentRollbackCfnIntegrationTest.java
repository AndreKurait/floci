package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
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

    // Catches: an attachment that a failed update had moved to another secret stayed there, the former secret lost its
    // connection data, and the stack ended in UPDATE_ROLLBACK_FAILED.
    @Test
    void aLaterFailureMovesTheAttachmentBackToItsFormerSecret() throws Exception {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        Stack created = stack.create(twoSecrets("First", ""));
        String first = output(created, "FirstArn");
        String second = output(created, "SecondArn");
        ObjectNode attached = (ObjectNode) secretJson(secrets, first);
        ObjectNode own = ((ObjectNode) secretJson(secrets, second)).put("host", "own.test");
        put(secrets, second, own);
        String failing = twoSecrets("Second", CfnStackWaits.failingResourceAfter("Attachment"));

        for (int attempt = 0; attempt < 2; attempt++) {
            stack.update(failing, "UPDATE_ROLLBACK_COMPLETE");

            assertTrue(attached.has("host"));
            assertEquals(attached, secretJson(secrets, first));
            assertEquals(own, secretJson(secrets, second));
            assertEquals(first, attachment());
            // A new attachment needs a password; the one that comes back does not.
            attached.remove("password");
            put(secrets, first, attached);
        }

        // The former secret has its attachment, and the other one is free.
        stack.update(twoSecrets("First", attachmentAfter("Other", "First")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(attached, secretJson(secrets, first));
        stack.update(twoSecrets("First", attachmentAfter("Other", "Second")), "UPDATE_COMPLETE");
        assertTrue(secretJson(secrets, second).has("dbInstanceIdentifier"));
    }

    @Test
    void anAttachmentMadeOnTheFormerSecretGoesBeforeTheOtherComesBack() throws Exception {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        Stack created = stack.create(twoSecrets("First", ""));
        String first = output(created, "FirstArn");
        JsonNode attached = secretJson(secrets, first);

        stack.update(twoSecrets("Second", attachmentAfter("Other", "First")
                + CfnStackWaits.failingResourceAfter("Other")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(attached, secretJson(secrets, first));
        assertEquals(first, attachment());
        assertFalse(secretJson(secrets, output(created, "SecondArn")).has("host"));
    }

    @Test
    void anUpdateKeptAfterItsFailureIsRolledBackLater() throws Exception {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        Stack created = stack.create(twoSecrets("First", ""));
        String first = output(created, "FirstArn");
        String second = output(created, "SecondArn");
        ObjectNode attached = (ObjectNode) secretJson(secrets, first);
        stack.updateWithoutRollback(twoSecrets("Second", CfnStackWaits.failingResourceAfter("Attachment")),
                "UPDATE_FAILED");
        assertFalse(secretJson(secrets, first).has("host"));
        assertTrue(secretJson(secrets, second).has("host"));
        put(secrets, first, MAPPER.createObjectNode().put("username", "admin"));

        stack.rollBack();

        attached.remove("password");
        assertEquals(attached, secretJson(secrets, first));
        assertFalse(secretJson(secrets, second).has("host"));
        assertEquals(first, attachment());
    }

    private String attachment() {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Attachment")).stackResourceDetail().physicalResourceId();
    }

    private static void put(SecretsManagerClient secrets, String secretArn, JsonNode value) {
        secrets.putSecretValue(request -> request.secretId(secretArn).secretString(value.toString()));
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

    private static String attachment(String logicalId, String secret, String more) {
        return """
                "%s": {
                  "Type": "AWS::SecretsManager::SecretTargetAttachment"%s,
                  "Properties": {
                    "SecretId": {"Ref": "%s"},
                    "TargetType": "AWS::RDS::DBInstance",
                    "TargetId": {"Ref": "DbOne"}
                  }
                }""".formatted(logicalId, more, secret);
    }

    private static String attachmentAfter(String logicalId, String secret) {
        return ",\n" + attachment(logicalId, secret, ", \"DependsOn\": \"Attachment\"");
    }

    private static String twoSecrets(String attached, String more) {
        return """
                {
                  "Resources": {
                    %s,
                    %s,
                    %s,
                    %s%s
                  },
                  "Outputs": {
                    "FirstArn": {"Value": {"Ref": "First"}},
                    "SecondArn": {"Value": {"Ref": "Second"}}
                  }
                }
                """.formatted(secret("First"), secret("Second"), database("DbOne"),
                attachment("Attachment", attached, ""), more);
    }

    private static String template(String target, boolean withSecondDatabase, String failing) {
        return """
                {
                  "Resources": {
                    %s,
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
                """.formatted(secret("Secret"), database("DbOne"),
                withSecondDatabase ? ",\n" + database("DbTwo") : "", target, failing);
    }
}
