package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.MskScramStacks.associate;
import static io.floci.aws.services.cloudformation.MskScramStacks.association;
import static io.floci.aws.services.cloudformation.MskScramStacks.secrets;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a stack changes the SCRAM secrets of a cluster only for who may change them directly. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationMskIamIntegrationTest {

    private static final String ASSOCIATE = "kafka:BatchAssociateScramSecret";
    private static final String DISASSOCIATE = "kafka:BatchDisassociateScramSecret";
    private static final String KAFKA = auth(ACCOUNT, "kafka");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void eachChangeOfAClustersSecretsNeedsThePermissionOfTheDirectCall() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String base = uniqueName("base-");
            Stack made = CfnStackWaits.createStack(owner, base, MskScramStacks.clustersAndSecrets(base),
                    "CREATE_COMPLETE");
            String cluster = output(made, "First");
            String one = output(made, "One");
            String two = output(made, "Two");
            associate(KAFKA, cluster, one);

            allow(iam, user, DISASSOCIATE);
            String refused = uniqueName("refused-");
            CfnStackWaits.createStack(caller, refused, association("", cluster, two), "ROLLBACK_COMPLETE");
            assertReason(owner, refused, ASSOCIATE);
            assertEquals(Set.of(one), secrets(KAFKA, cluster));
            CfnStackWaits.deleteStack(owner, refused);

            allow(iam, user, ASSOCIATE);
            String stack = uniqueName("secrets-");
            CfnStackWaits.createStack(caller, stack, association("", cluster, two), "CREATE_COMPLETE");
            assertEquals(Set.of(one, two), secrets(KAFKA, cluster));
            CfnStackWaits.updateStack(caller, stack, association("", cluster, one), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(owner, stack, DISASSOCIATE);
            assertEquals(Set.of(one, two), secrets(KAFKA, cluster));

            allow(iam, user, DISASSOCIATE);
            CfnStackWaits.updateStack(caller, stack, association("", cluster, one), "UPDATE_COMPLETE");
            assertEquals(Set.of(one), secrets(KAFKA, cluster));
            CfnStackWaits.updateStack(caller, stack, association("", cluster, one, two), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(owner, stack, ASSOCIATE);
            assertEquals(Set.of(one), secrets(KAFKA, cluster));

            CfnStackWaits.updateStack(caller, stack,
                    association(CfnStackWaits.failingResourceAfter("Associated"), cluster), "UPDATE_ROLLBACK_FAILED");
            assertEquals(Set.of(), secrets(KAFKA, cluster));
            allow(iam, user, ASSOCIATE);
            caller.continueUpdateRollback(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Set.of(one), secrets(KAFKA, cluster));

            caller.deleteStack(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "DELETE_FAILED");
            assertEquals(Set.of(one), secrets(KAFKA, cluster));

            allow(iam, user, DISASSOCIATE);
            CfnStackWaits.deleteStack(caller, stack);
            assertEquals(Set.of(), secrets(KAFKA, cluster));
            CfnStackWaits.deleteStack(owner, base);
        }
    }

    private static void allow(String iam, String user, String... actions) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                policyOf(Stream.concat(Stream.of("cloudformation:*"), Arrays.stream(actions))
                        .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","))));
    }

    private static void assertReason(CloudFormationClient stacks, String stack, String action) {
        String reasons = stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason).filter(Objects::nonNull).collect(Collectors.joining("\n"));
        assertTrue(reasons.contains(action), reasons);
    }
}
