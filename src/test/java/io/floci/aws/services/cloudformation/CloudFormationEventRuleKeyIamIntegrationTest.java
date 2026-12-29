package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.KmsKeyFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.ResourceNotFoundException;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, a stack makes and changes a rule on an event bus encrypted with a customer managed key only
 * for whoever may {@code kms:Decrypt} with that key, as {@code PutRule} and {@code PutTargets} ask of their caller.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationEventRuleKeyIamIntegrationTest {

    private static final String STACKS = statement("Allow", "cloudformation:*", "*") + ","
            + statement("Allow", "events:*", "*");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("rule-key-");
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private EventBridgeClient events;
    private String user;
    private String key;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        events = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            key = kms.createKey(request -> request.description(name).policy(KmsKeyFixtures.allowing(ACCOUNT,
                    "events.amazonaws.com", List.of("kms:*")))).keyMetadata().arn();
        }
        events.createEventBus(request -> request.name(name).kmsKeyIdentifier(key));
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        events.deleteEventBus(request -> request.name(name));
        root.close();
        caller.close();
        events.close();
    }

    @Test
    void aRuleNeedsTheBusKeyOfWhoeverRunsTheStack() {
        allow(STACKS);
        caller.createStack(request -> request.stackName(name).templateBody(template("made", "")));
        CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
        assertThrows(ResourceNotFoundException.class, this::description);
        CfnStackWaits.deleteStack(root, name);

        allow(STACKS + "," + statement("Allow", "kms:Decrypt", key));
        caller.createStack(request -> request.stackName(name).templateBody(template("made", "")));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        assertEquals("made", description());

        allow(STACKS);
        caller.updateStack(request -> request.stackName(name).templateBody(template("changed", "")));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("made", description());

        // An update that leaves the rule's properties alone asks nothing of the bus's key.
        caller.updateStack(request -> request.stackName(name).templateBody(template("made",
                "\"Metadata\": {\"note\": \"same rule\"},")));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_COMPLETE");
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statements));
    }

    private String description() {
        return events.describeRule(request -> request.name(name).eventBusName(name)).description();
    }

    private String template(String description, String attributes) {
        return """
                {"Resources": {"Rule": {"Type": "AWS::Events::Rule", %s "Properties": {"Name": "%s",
                 "EventBusName": "%s", "Description": "%s", "EventPattern": {"source": ["orders"]},
                 "Targets": [{"Id": "q", "Arn": "arn:aws:sqs:us-east-1:%s:orders"}]}}}}
                """.formatted(attributes, name, name, description, ACCOUNT);
    }
}
