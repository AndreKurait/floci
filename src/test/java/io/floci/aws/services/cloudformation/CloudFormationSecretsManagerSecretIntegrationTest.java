package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.SecretsManagerService.ReplicaRegion;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a stack does with the {@code Description} and {@code ReplicaRegions} of an {@code AWS::SecretsManager::Secret}. */
@QuarkusTest
class CloudFormationSecretsManagerSecretIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String REGION = "us-east-1";

    @Inject
    SecretsManagerService secrets;

    @Test
    void updateStackThatDropsTheSecretDescriptionClearsItAndAReAddSetsItAgain() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-desc-drop-" + suffix;
        String name = "cfn-secret-desc-drop/" + suffix;
        deploy("CreateStack", stackName, secretTemplate(name, "v1", ", \"Description\": \"orig\""), "CREATE_COMPLETE");
        assertEquals("orig", secrets.describeSecret(name, REGION).getDescription());

        deploy("UpdateStack", stackName, secretTemplate(name, "v1", ""), "UPDATE_COMPLETE");
        assertNull(secrets.describeSecret(name, REGION).getDescription());

        deploy("UpdateStack", stackName, secretTemplate(name, "v1", ", \"Description\": \"back\""), "UPDATE_COMPLETE");
        assertEquals("back", secrets.describeSecret(name, REGION).getDescription());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    @Test
    void updateStackWhoseSecretDescriptionBecomesNoValueClearsIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-desc-novalue-" + suffix;
        String name = "cfn-secret-desc-novalue/" + suffix;
        deploy("CreateStack", stackName, secretTemplate(name, "v1", ", \"Description\": \"orig\""), "CREATE_COMPLETE");

        deploy("UpdateStack", stackName, secretTemplate(name, "v1",
                ", \"Description\": {\"Fn::If\": [\"Off\", {\"Ref\": \"AWS::NoValue\"}, \"orig\"]}"), "UPDATE_COMPLETE");

        assertNull(secrets.describeSecret(name, REGION).getDescription());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    @Test
    void changedSecretDescriptionAppliesAndAnEmptyOneIsStoredAsGivenUntilALaterDropClearsIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-desc-empty-" + suffix;
        String name = "cfn-secret-desc-empty/" + suffix;
        deploy("CreateStack", stackName, secretTemplate(name, "v1", ", \"Description\": \"orig\""), "CREATE_COMPLETE");

        deploy("UpdateStack", stackName, secretTemplate(name, "v1", ", \"Description\": \"changed\""),
                "UPDATE_COMPLETE");
        assertEquals("changed", secrets.describeSecret(name, REGION).getDescription());

        deploy("UpdateStack", stackName, secretTemplate(name, "v1", ", \"Description\": \"\""), "UPDATE_COMPLETE");
        assertEquals("", secrets.describeSecret(name, REGION).getDescription());

        deploy("UpdateStack", stackName, secretTemplate(name, "v1", ""), "UPDATE_COMPLETE");
        assertNull(secrets.describeSecret(name, REGION).getDescription());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    // Catches: a secret whose Type is dropped on the way, and a replica that does not say which partner holds it.
    @Test
    void typeIsStoredChangedInPlaceAndKeptWhenDropped() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-type-" + suffix;
        String name = "cfn-secret-type/" + suffix;
        deploy("CreateStack", stackName, secretTemplate(name, "v1",
                ", \"Type\": \"SnowflakePat\", \"ReplicaRegions\": [{\"Region\": \"us-west-2\"}]"), "CREATE_COMPLETE");
        Secret created = secrets.describeSecret(name, REGION);
        assertEquals("SnowflakePat", created.getType());
        assertEquals("SnowflakePat", secrets.describeSecret(name, "us-west-2").getType());

        deploy("UpdateStack", stackName, secretTemplate(name, "v1", ", \"Type\": \"DatadogApiKey\""),
                "UPDATE_COMPLETE");
        assertEquals("DatadogApiKey", secrets.describeSecret(name, REGION).getType());
        assertEquals(created.getArn(), secrets.describeSecret(name, REGION).getArn());

        deploy("UpdateStack", stackName, secretTemplate(name, "v2", ""), "UPDATE_COMPLETE");
        assertEquals("DatadogApiKey", secrets.describeSecret(name, REGION).getType());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    @Test
    void secretDescriptionSetOutsideTheStackSurvivesAnUpdateThatNeverDeclaredIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-desc-outside-" + suffix;
        String name = "cfn-secret-desc-outside/" + suffix;
        deploy("CreateStack", stackName, secretTemplate(name, "v1", ""), "CREATE_COMPLETE");
        secrets.updateSecret(name, "outside", null, REGION);

        deploy("UpdateStack", stackName, secretTemplate(name, "v2", ""), "UPDATE_COMPLETE");

        assertEquals("outside", secrets.describeSecret(name, REGION).getDescription());
        assertEquals("v2", secrets.getSecretValue(name, null, null, REGION).getSecretString());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    @Test
    void droppingTheSecretDescriptionLeavesTheSecretValueAlone() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-desc-others-" + suffix;
        String name = "cfn-secret-desc-others/" + suffix;
        deploy("CreateStack", stackName, secretTemplate(name, "v1", ", \"Description\": \"orig\""), "CREATE_COMPLETE");

        deploy("UpdateStack", stackName, secretTemplate(name, "v1", ""), "UPDATE_COMPLETE");

        Secret stored = secrets.describeSecret(name, REGION);
        assertEquals(name, stored.getName());
        assertEquals("v1", secrets.getSecretValue(name, null, null, REGION).getSecretString());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    @Test
    void declaredReplicaRegionsAreAddedAndDroppedAndLeaveWithTheStack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-replicas-" + suffix;
        String name = "cfn-secret-replicas/" + suffix;
        deploy("CreateStack", stackName, secretTemplate(name, "v1",
                ", \"ReplicaRegions\": [{\"Region\": \"us-west-2\"}]"), "CREATE_COMPLETE");
        assertEquals("v1", secrets.getSecretValue(name, null, null, "us-west-2").getSecretString());
        secrets.replicateSecretToRegions(name, List.of(new ReplicaRegion("eu-central-1", null)), false, REGION);

        deploy("UpdateStack", stackName, secretTemplate(name, "v2",
                ", \"ReplicaRegions\": [{\"Region\": \"eu-west-1\"}]"), "UPDATE_COMPLETE");

        assertEquals(Set.of("eu-central-1", "eu-west-1"), secrets.describeSecret(name, REGION).getReplicationStatus()
                .stream().map(Secret.ReplicaStatus::region).collect(Collectors.toSet()));
        assertEquals("v2", secrets.getSecretValue(name, null, null, "eu-west-1").getSecretString());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
        for (String region : List.of(REGION, "us-west-2", "eu-west-1", "eu-central-1")) {
            assertThrows(AwsException.class, () -> secrets.describeSecret(name, region), region);
        }
    }

    @Test
    void aReplicaRegionThatIsTheSecretsOwnFailsTheStackAndLeavesNoSecret() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "cfn-secret-own-region/" + suffix;

        deploy("CreateStack", "cfn-secret-own-region-" + suffix, secretTemplate(name, "v1",
                ", \"ReplicaRegions\": [{\"Region\": \"us-east-1\"}]"), "ROLLBACK_COMPLETE");

        assertThrows(AwsException.class, () -> secrets.describeSecret(name, REGION));
    }

    /** Recorded by AWS: Ref and Fn::GetAtt Id are both the secret's ARN. */
    @Test
    void theIdOfASecretIsItsArn() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-secret-id-" + suffix;
        String name = "cfn-secret-id/" + suffix;
        deploy("CreateStack", stackName, """
                {"Resources": {
                  "Secret": {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "%s"}},
                  "Copy": {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "%s-copy",
                    "SecretString": {"Fn::Join": [" ", [{"Fn::GetAtt": ["Secret", "Id"]}, {"Ref": "Secret"}]]}}}}}
                """.formatted(name, name), "CREATE_COMPLETE");

        String arn = secrets.describeSecret(name, REGION).getArn();
        assertEquals(arn + " " + arn, secrets.getSecretValue(name + "-copy", null, null, REGION).getSecretString());
        CfnStackWaits.deleteStack(stackName, CFN_AUTH);
    }

    private static void deploy(String action, String stackName, String template, String expectedStatus) {
        CfnRequests.deploy(action, stackName, template, CFN_AUTH, expectedStatus);
    }

    /** A named secret; {@code extraProperties} is appended to its properties. */
    private static String secretTemplate(String name, String value, String extraProperties) {
        return """
                {
                  "Conditions": {"Off": {"Fn::Equals": ["a", "a"]}},
                  "Resources": {
                    "Secret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "Properties": {"Name": "%s", "SecretString": "%s"%s}
                    }
                  }
                }
                """.formatted(name, value, extraProperties);
    }
}
