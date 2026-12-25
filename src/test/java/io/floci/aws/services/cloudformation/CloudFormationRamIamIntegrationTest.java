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
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ram.RamClient;
import software.amazon.awssdk.services.ram.model.ResourceOwner;
import software.amazon.awssdk.services.ram.model.ResourceShareAssociation;
import software.amazon.awssdk.services.ram.model.ResourceShareAssociationType;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a stack shares the account's resources only for who may share them directly. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationRamIamIntegrationTest {

    private static final String CREATE = "ram:CreateResourceShare";
    private static final String UPDATE = "ram:UpdateResourceShare";
    private static final String DELETE = "ram:DeleteResourceShare";
    private static final String ASSOCIATE = "ram:AssociateResourceShare";
    private static final String DISASSOCIATE = "ram:DisassociateResourceShare";
    private static final String PERMISSION = "arn:aws:ram::aws:permission/AWSRAMDefaultPermissionSubnet";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    CloudFormationService stacks;

    @Test
    void eachChangeOfASharesUsersNeedsThePermissionOfTheDirectCall() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (RamClient ram = AwsTestClients.create(RamClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String arn = ram.createResourceShare(r -> r.name(user)).resourceShare().resourceShareArn();
            String joins = """
                    {"Resources": {"Joins": {"Type": "AWS::RAM::PrincipalAssociation", "Properties": {
                      "ResourceShareArn": "%s", "Principal": "111111111111"}}}}""".formatted(arn);
            allow(iam, user, DISASSOCIATE);
            assertRefused(owner, caller, joins, ASSOCIATE);
            assertEquals(Set.of(), principals(ram, arn));
            allow(iam, user, ASSOCIATE);
            String stack = uniqueName("joins-");
            CfnStackWaits.createStack(caller, stack, joins, "CREATE_COMPLETE");
            assertEquals(Set.of("111111111111"), principals(ram, arn));
            caller.deleteStack(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "DELETE_FAILED");
            assertEquals(Set.of("111111111111"), principals(ram, arn));
            allow(iam, user, DISASSOCIATE);
            CfnStackWaits.deleteStack(caller, stack);
            assertEquals(Set.of(), principals(ram, arn));

            allow(iam, user, ASSOCIATE, DISASSOCIATE, UPDATE, DELETE);
            String name = uniqueName("share-");
            assertRefused(owner, caller, share(name, "111111111111"), CREATE);
            assertTrue(ram.getResourceShares(r -> r.resourceOwner(ResourceOwner.SELF).name(name)).resourceShares()
                    .isEmpty());
            allow(iam, user, CREATE);
            String shares = uniqueName("shares-");
            CfnStackWaits.createStack(caller, shares, share(name, "111111111111"), "CREATE_COMPLETE");
            String made = ram.getResourceShares(r -> r.resourceOwner(ResourceOwner.SELF).name(name)).resourceShares()
                    .getFirst().resourceShareArn();
            String changed = share(name + "-new", "222222222222");
            for (String missing : Set.of(UPDATE, ASSOCIATE, DISASSOCIATE)) {
                allow(iam, user, Stream.of(UPDATE, ASSOCIATE, DISASSOCIATE).filter(action -> !action.equals(missing))
                        .toArray(String[]::new));
                CfnStackWaits.updateStack(caller, shares, changed, "UPDATE_ROLLBACK_COMPLETE");
                assertReason(owner, shares, missing);
                assertEquals(Set.of("111111111111"), principals(ram, made));
            }
            allow(iam, user, UPDATE, ASSOCIATE, DISASSOCIATE);
            CfnStackWaits.updateStack(caller, shares, changed, "UPDATE_COMPLETE");
            assertEquals(Set.of("222222222222"), principals(ram, made));
            caller.deleteStack(request -> request.stackName(shares));
            CfnStackWaits.awaitStatus(owner, shares, "DELETE_FAILED");
            allow(iam, user, DELETE);
            CfnStackWaits.deleteStack(caller, shares);
        }
    }

    @Test
    void aStackOpensNoShareThatAPolicyKeepsInTheOrganization() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(
                statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "ram:*", "*") + """
                ,{"Effect": "Deny", "Action": ["ram:CreateResourceShare", "ram:UpdateResourceShare"],
                  "Resource": "*", "Condition": {"Bool": {"ram:RequestedAllowsExternalPrincipals": "true"}}},
                {"Effect": "Deny", "Action": "ram:CreateResourceShare", "Resource": "*", "Condition": {
                  "ForAnyValue:ArnEquals": {"ram:RequestedPermissionArns": "%s"}}}""".formatted(PERMISSION)));
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String name = uniqueName("share-");
            String open = "{\"Resources\": {\"Share\": {\"Type\": \"AWS::RAM::ResourceShare\", \"Properties\": {"
                    + "\"Name\": \"" + name + "\", \"AllowExternalPrincipals\": true}}}}";
            assertRefused(owner, caller, open, CREATE);
            assertRefused(owner, caller, open.replace(", \"AllowExternalPrincipals\": true", ""), CREATE);
            assertRefused(owner, caller, open.replace("true", "false, \"PermissionArns\": [\"" + PERMISSION + "\"]"),
                    CREATE);
            String stack = uniqueName("kept-");
            CfnStackWaits.createStack(caller, stack, open.replace("true", "false"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, open, "UPDATE_ROLLBACK_COMPLETE");
            assertReason(owner, stack, UPDATE);

            CfnStackWaits.updateStack(owner, stack, open, "UPDATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, failing(open.replace("true", "false")), "UPDATE_ROLLBACK_FAILED");
            continueRollback(owner, stack);
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    /** A principal is one of a request only where the update, or its rollback, gives it to the share. */
    @Test
    void aStackSharesWithNoPrincipalThatAPolicyKeepsOut() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(
                statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "ram:*", "*") + """
                ,{"Effect": "Deny", "Action": "ram:AssociateResourceShare", "Resource": "*", "Condition": {
                  "ForAnyValue:StringEquals": {"ram:RequestedPrincipals": "222222222222"}}}"""));
        try (RamClient ram = AwsTestClients.create(RamClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String name = uniqueName("share-");
            String stack = uniqueName("principals-");
            CfnStackWaits.createStack(caller, stack, share(name, "111111111111"), "CREATE_COMPLETE");
            String made = ram.getResourceShares(r -> r.resourceOwner(ResourceOwner.SELF).name(name)).resourceShares()
                    .getFirst().resourceShareArn();

            String both = share(name, "111111111111", "222222222222");
            CfnStackWaits.updateStack(caller, stack, both, "UPDATE_ROLLBACK_COMPLETE");
            assertReason(owner, stack, ASSOCIATE);
            assertEquals(Set.of("111111111111"), principals(ram, made));

            CfnStackWaits.updateStack(owner, stack, both, "UPDATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, share(name, "222222222222", "333333333333"), "UPDATE_COMPLETE");
            assertEquals(Set.of("222222222222", "333333333333"), principals(ram, made));
            Map<String, String> kept = stacks.describeStacks(stack, "us-east-1", ACCOUNT).getFirst().getResources()
                    .get("Share").getAttributes();
            assertFalse(kept.containsKey("__FlociHandlerValues"), kept::toString);

            CfnStackWaits.updateStack(caller, stack, failing(share(name, "333333333333")), "UPDATE_ROLLBACK_FAILED");
            assertEquals(Set.of("333333333333"), principals(ram, made));
            owner.continueUpdateRollback(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Set.of("222222222222", "333333333333"), principals(ram, made));
            CfnStackWaits.deleteStack(owner, stack);
        }
    }

    @Test
    void aRollbackSharesAndUnsharesOnlyForWhoMay() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (RamClient ram = AwsTestClients.create(RamClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String name = uniqueName("share-");
            String stack = uniqueName("undone-");
            String one = share(name, "111111111111");
            String two = share(name, "111111111111", "222222222222");
            CfnStackWaits.createStack(owner, stack, two, "CREATE_COMPLETE");
            String made = ram.getResourceShares(r -> r.resourceOwner(ResourceOwner.SELF).name(name)).resourceShares()
                    .getFirst().resourceShareArn();

            // An update that is refused itself changed nothing, so its rollback needs nothing.
            for (String allowed : List.of(DISASSOCIATE, ASSOCIATE)) {
                allow(iam, user, allowed);
                CfnStackWaits.updateStack(caller, stack, share(name, "333333333333"), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(Set.of("111111111111", "222222222222"), principals(ram, made));
            }

            allow(iam, user, DISASSOCIATE);
            CfnStackWaits.updateStack(caller, stack, failing(one), "UPDATE_ROLLBACK_FAILED");
            assertReason(owner, stack, "is not authorized to perform: " + ASSOCIATE);
            assertEquals(Set.of("111111111111"), principals(ram, made));
            allow(iam, user, ASSOCIATE);
            continueRollback(caller, stack);
            assertEquals(Set.of("111111111111", "222222222222"), principals(ram, made));

            CfnStackWaits.updateStack(owner, stack, one, "UPDATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, failing(two), "UPDATE_ROLLBACK_FAILED");
            assertReason(owner, stack, "is not authorized to perform: " + DISASSOCIATE);
            assertEquals(Set.of("111111111111", "222222222222"), principals(ram, made));
            allow(iam, user, DISASSOCIATE);
            continueRollback(caller, stack);
            assertEquals(Set.of("111111111111"), principals(ram, made));
            CfnStackWaits.deleteStack(owner, stack);
        }
    }

    private static String failing(String share) {
        return share.replace("}}}}", "}}" + CfnStackWaits.failingResourceAfter("Share") + "}}");
    }

    private static void continueRollback(CloudFormationClient stacks, String stack) {
        stacks.continueUpdateRollback(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(stacks, stack, "UPDATE_ROLLBACK_COMPLETE");
    }

    private static String share(String name, String... principals) {
        return """
                {"Resources": {"Share": {"Type": "AWS::RAM::ResourceShare", "Properties": {
                  "Name": "%s", "Principals": ["%s"]}}}}""".formatted(name, String.join("\", \"", principals));
    }

    private static void assertRefused(CloudFormationClient owner, CloudFormationClient caller, String template,
                                      String action) {
        String stack = uniqueName("refused-");
        CfnStackWaits.createStack(caller, stack, template, "ROLLBACK_COMPLETE");
        assertReason(owner, stack, action);
        CfnStackWaits.deleteStack(owner, stack);
    }

    private static Set<String> principals(RamClient ram, String share) {
        return ram.getResourceShareAssociations(r -> r.associationType(ResourceShareAssociationType.PRINCIPAL)
                .resourceShareArns(share)).resourceShareAssociations().stream()
                .map(ResourceShareAssociation::associatedEntity).collect(Collectors.toSet());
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
