package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.IdentityStoreStacks.group;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.member;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.membership;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.only;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.user;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a stack changes an identity store only for who may do so directly. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationIdentityStoreIamIntegrationTest {

    private static final String ACCOUNT = "940000000105";
    private static final String STORE = "d-0a1b2c3d4f";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void eachChangeNeedsThePermissionOfTheDirectCall() {
        String iam = auth(ACCOUNT, "iam");
        String identities = auth(ACCOUNT, "identitystore");
        String limited = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, limited);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String name = uniqueName("person-");
            allow(iam, limited, "identitystore:UpdateUser", "identitystore:UpdateGroup");
            assertRefused(owner, caller, only(user(STORE, name, "")), "identitystore:CreateUser");
            assertRefused(owner, caller, only(group(STORE, name, "")), "identitystore:CreateGroup");
            allow(iam, limited, "identitystore:CreateUser", "identitystore:CreateGroup");
            String users = create(caller, only(user(STORE, name, "")));
            String groups = create(caller, only(group(STORE, name, "")));
            String userId = id(owner, users);
            String groupId = id(owner, groups);

            String joined = only(membership(STORE, '"' + groupId + '"', '"' + userId + '"'));
            assertRefused(owner, caller, joined, "identitystore:CreateGroupMembership");
            assertEquals(false, member(identities, STORE, groupId, userId));
            allow(iam, limited, "identitystore:CreateGroupMembership");
            String memberships = create(caller, joined);
            assertEquals(true, member(identities, STORE, groupId, userId));

            String title = ", \"Title\": \"Lead\"";
            CfnStackWaits.updateStack(caller, users, only(user(STORE, name, title)), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(owner, users, "identitystore:UpdateUser");
            String description = ", \"Description\": \"Leads\"";
            CfnStackWaits.updateStack(caller, groups, only(group(STORE, name, description)),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertReason(owner, groups, "identitystore:UpdateGroup");

            assertKept(owner, caller, memberships, "identitystore:DeleteGroupMembership");
            assertKept(owner, caller, groups, "identitystore:DeleteGroup");
            assertKept(owner, caller, users, "identitystore:DeleteUser");
            assertEquals(true, member(identities, STORE, groupId, userId));
            allow(iam, limited, "identitystore:DeleteGroupMembership", "identitystore:DeleteGroup",
                    "identitystore:DeleteUser");
            for (String stack : new String[] {memberships, groups, users}) {
                CfnStackWaits.deleteStack(caller, stack);
            }
        }
    }

    /** The ID in the {@code Ref} of the only resource of {@code stack}: a user's ARN, or a group's ID and store. */
    private static String id(CloudFormationClient owner, String stack) {
        Stack made = owner.describeStacks(request -> request.stackName(stack)).stacks().getFirst();
        String ref = output(made, "R").split("\\|")[0];
        return ref.substring(ref.lastIndexOf('/') + 1);
    }

    private static String create(CloudFormationClient caller, String template) {
        String stack = uniqueName("allowed-");
        CfnStackWaits.createStack(caller, stack, template, "CREATE_COMPLETE");
        return stack;
    }

    private static void assertRefused(CloudFormationClient owner, CloudFormationClient caller, String template,
                                      String action) {
        String stack = uniqueName("refused-");
        CfnStackWaits.createStack(caller, stack, template, "ROLLBACK_COMPLETE");
        assertReason(owner, stack, action);
        CfnStackWaits.deleteStack(owner, stack);
    }

    private static void assertKept(CloudFormationClient owner, CloudFormationClient caller, String stack,
                                   String action) {
        caller.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(owner, stack, "DELETE_FAILED");
        assertReason(owner, stack, action);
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
