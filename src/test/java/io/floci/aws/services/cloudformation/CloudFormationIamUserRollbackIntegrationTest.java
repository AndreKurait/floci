package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Group;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Tag;
import software.amazon.awssdk.services.iam.model.User;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.IamRollbackTemplates.ADMIN;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.OUTSIDE;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.POWER_USER;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.READ_ONLY;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.boundary;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.inline;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.managed;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An update that changes an {@code AWS::IAM::User} in place and then fails on a later resource leaves
 * the user with the permissions, groups, path and tags it had before.
 */
@QuarkusTest
class CloudFormationIamUserRollbackIntegrationTest {

    private static final String MANAGED = managed(READ_ONLY, POWER_USER);
    private static final String INLINE = inline(policy("kept", "s3:GetObject"), policy("dropped", "s3:ListBucket"));
    private static final String BOUNDARY = boundary(READ_ONLY);
    private static final String GROUPS = groups("kept", "dropped");
    private static final String PATH = "\"Path\": \"/before/\"";
    private static final String TAGS = tags("kept", "before", "dropped", "before");
    private static final String PASSWORD = "\"LoginProfile\": {\"Password\": \"Tr0ub4dor&3-fixture\"}";
    private static final List<String> GROUP_NAMES = List.of("kept", "dropped", "added", "outside");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-user-rollback");

    /** The groups come from IAM, so the stack changes nothing but the user. */
    @BeforeEach
    void createGroups() {
        GROUP_NAMES.forEach(group -> iam().createGroup(r -> r.groupName(stack.name() + "-" + group)));
    }

    /** Runs before the extension deletes the stack, whose user delete accepts a group it is no longer in. */
    @AfterEach
    void deleteGroups() {
        for (String group : GROUP_NAMES) {
            String name = stack.name() + "-" + group;
            iam().getGroup(r -> r.groupName(name)).users().forEach(user ->
                    iam().removeUserFromGroup(r -> r.groupName(name).userName(user.userName())));
            iam().deleteGroup(r -> r.groupName(name));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inPlaceChanges")
    void failedUpdateRestoresAUserChangedInPlace(String change, String changed) {
        String userName = userName(stack.create(template(base(), "")));
        iam().attachUserPolicy(r -> r.userName(userName).policyArn(OUTSIDE));
        iam().addUserToGroup(r -> r.userName(userName).groupName(stack.name() + "-outside"));
        UserState original = state(userName);
        assertEquals(Set.of(READ_ONLY, POWER_USER, OUTSIDE), original.managedPolicies());
        assertEquals(Set.of("kept", "dropped", "outside"), original.groups());

        Stack rolledBack = stack.update(template(changed, CfnStackWaits.failingResourceAfter("User")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(original, state(userName));
        assertEquals(original.arn(), CfnStackWaits.output(rolledBack, "UserArn"));
    }

    private static Stream<Arguments> inPlaceChanges() {
        return Stream.of(
                Arguments.of("managed policies added and removed",
                        properties(managed(READ_ONLY, ADMIN), INLINE, BOUNDARY, GROUPS, PATH, TAGS)),
                Arguments.of("managed policy attached outside the stack declared as well",
                        properties(managed(OUTSIDE, ADMIN), INLINE, BOUNDARY, GROUPS, PATH, TAGS)),
                Arguments.of("inline policies added, changed and removed",
                        properties(MANAGED, inline(policy("kept", "s3:*"), policy("added", "iam:*")),
                                BOUNDARY, GROUPS, PATH, TAGS)),
                Arguments.of("permissions boundary changed",
                        properties(MANAGED, INLINE, boundary(ADMIN), GROUPS, PATH, TAGS)),
                Arguments.of("permissions boundary removed",
                        properties(MANAGED, INLINE, GROUPS, PATH, TAGS)),
                Arguments.of("groups added and removed",
                        properties(MANAGED, INLINE, BOUNDARY, groups("kept", "added", "outside"), PATH, TAGS)),
                Arguments.of("path changed",
                        properties(MANAGED, INLINE, BOUNDARY, GROUPS, "\"Path\": \"/after/\"", TAGS)),
                Arguments.of("tags added, changed and removed",
                        properties(MANAGED, INLINE, BOUNDARY, GROUPS, PATH, tags("kept", "after", "added", "after"))),
                Arguments.of("everything changed at once",
                        properties(managed(ADMIN), inline(policy("kept", "s3:*"), policy("added", "iam:*")),
                                boundary(ADMIN), groups("added"), "\"Path\": \"/after/\"",
                                tags("kept", "after", "added", "after"))),
                Arguments.of("everything dropped from the template", ""));
    }

    /** What the stack recorded as its own is rolled back too, or the next update would remove the wrong grants. */
    @Test
    void updateAfterTheRollbackRemovesOnlyWhatTheStackAdded() {
        String userName = userName(stack.create(template(base(), "")));
        iam().attachUserPolicy(r -> r.userName(userName).policyArn(OUTSIDE));
        iam().addUserToGroup(r -> r.userName(userName).groupName(stack.name() + "-outside"));
        stack.update(template(properties(managed(OUTSIDE, ADMIN), inline(policy("added", "iam:*")),
                groups("outside", "added")), CfnStackWaits.failingResourceAfter("User")), "UPDATE_ROLLBACK_COMPLETE");

        stack.update(template("", ""), "UPDATE_COMPLETE");

        UserState updated = state(userName);
        assertEquals(Set.of(OUTSIDE), updated.managedPolicies());
        assertEquals(Set.of("outside"), updated.groups());
        assertEquals(Map.of(), updated.inlinePolicies());
    }

    /**
     * {@code Overlap} writes over the user's inline policy after the update and is deleted by the rollback,
     * so the user's policy is no longer what the update left. What the update attached comes off anyway, and the
     * policies and the console password the user had wait until that is settled.
     */
    @Test
    void continuedRollbackFinishesOnceTheOverwrittenPolicyIsBack() {
        String userName = userName(stack.create(template(properties(managed(READ_ONLY),
                inline(policy("app", "s3:GetObject")), PASSWORD), "")));
        String original = state(userName).inlinePolicies().get("app");
        stack.update(template(properties(managed(ADMIN), inline(policy("app", "s3:*"))), """
                ,
                  "Overlap": {"Type": "AWS::IAM::Policy", "Properties": {"Users": [{"Ref": "User"}], %s}}%s"""
                .formatted(policy("app", "s3:ListBucket").strip().replaceAll("^\\{|}$", ""),
                        CfnStackWaits.failingResourceAfter("Overlap"))), "UPDATE_ROLLBACK_FAILED");
        assertEquals(Set.of(), state(userName).managedPolicies());
        assertEquals(Map.of(), state(userName).inlinePolicies());
        assertThrows(NoSuchEntityException.class, () -> iam().getLoginProfile(r -> r.userName(userName)));

        iam().putUserPolicy(r -> r.userName(userName).policyName("app").policyDocument(original));
        CfnStackWaits.continueUpdateRollback(stack.name(), null);

        CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("app", original), state(userName).inlinePolicies());
        assertEquals(Set.of(READ_ONLY), state(userName).managedPolicies());
        assertHasPasswordOfThePreviousTemplate(userName);
    }

    @Test
    void failedUpdateTakesOffTheConsolePasswordItCreated() {
        String userName = userName(stack.create(template(PATH, "")));

        stack.update(template(properties(PATH, PASSWORD), CfnStackWaits.failingResourceAfter("User")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the console password the failed update gave a user who had none.
        assertThrows(NoSuchEntityException.class, () -> iam().getLoginProfile(r -> r.userName(userName)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", """
            , "LoginProfile": {"Password": "An0ther&5-fixture", "PasswordResetRequired": true}"""})
    void failedUpdateGivesTheUserItsConsolePasswordBack(String loginProfile) {
        String userName = userName(stack.create(template(properties(PATH, PASSWORD), "")));

        stack.update(template("\"Path\": \"/after/\"" + loginProfile, CfnStackWaits.failingResourceAfter("User")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that ends well for a user who cannot sign in with the password it had.
        assertEquals("/before/", iam().getUser(r -> r.userName(userName)).user().path());
        assertFalse(iam().getLoginProfile(r -> r.userName(userName)).loginProfile().passwordResetRequired());
        assertHasPasswordOfThePreviousTemplate(userName);
    }

    /** The user proves its password by changing it, for which IAM wants the old one. */
    private void assertHasPasswordOfThePreviousTemplate(String userName) {
        AccessKey key = iam().createAccessKey(r -> r.userName(userName)).accessKey();
        try (IamClient user = AwsTestClients.create(IamClient.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.US_EAST_1)) {
            user.changePassword(r -> r.oldPassword("Tr0ub4dor&3-fixture").newPassword("Th1rd&7-fixture"));
        }
    }

    private record UserState(String userId, String arn, String boundary, Set<String> managedPolicies,
                             Map<String, String> inlinePolicies, Set<String> groups, Map<String, String> tags) {
    }

    private UserState state(String userName) {
        User user = iam().getUser(r -> r.userName(userName)).user();
        return new UserState(user.userId(), user.arn(),
                user.permissionsBoundary() == null ? null : user.permissionsBoundary().permissionsBoundaryArn(),
                iam().listAttachedUserPolicies(r -> r.userName(userName)).attachedPolicies().stream()
                        .map(AttachedPolicy::policyArn).collect(Collectors.toSet()),
                iam().listUserPolicies(r -> r.userName(userName)).policyNames().stream()
                        .collect(Collectors.toMap(Function.identity(), name -> iam().getUserPolicy(
                                r -> r.userName(userName).policyName(name)).policyDocument())),
                iam().listGroupsForUser(r -> r.userName(userName)).groups().stream().map(Group::groupName)
                        .map(name -> name.substring(stack.name().length() + 1)).collect(Collectors.toSet()),
                iam().listUserTags(r -> r.userName(userName)).tags().stream()
                        .collect(Collectors.toMap(Tag::key, Tag::value)));
    }

    private IamClient iam() {
        return stack.client(IamClient.builder());
    }

    private static String userName(Stack current) {
        return CfnStackWaits.output(current, "UserName");
    }

    private static String base() {
        return properties(MANAGED, INLINE, BOUNDARY, GROUPS, PATH, TAGS);
    }

    private static String properties(String... properties) {
        return String.join(", ", properties);
    }

    private static String groups(String... names) {
        return Stream.of(names).map(name -> "{\"Fn::Sub\": \"${AWS::StackName}-" + name + "\"}")
                .collect(Collectors.joining(", ", "\"Groups\": [", "]"));
    }

    private static String tags(String firstKey, String firstValue, String secondKey, String secondValue) {
        return """
                "Tags": [{"Key": "%s", "Value": "%s"}, {"Key": "%s", "Value": "%s"}]"""
                .formatted(firstKey, firstValue, secondKey, secondValue);
    }

    private static String template(String userProperties, String laterResource) {
        return """
                {"Resources": {
                  "User": {"Type": "AWS::IAM::User", "Properties": {%s}}%s
                },
                "Outputs": {
                  "UserName": {"Value": {"Ref": "User"}},
                  "UserArn": {"Value": {"Fn::GetAtt": ["User", "Arn"]}}
                }}""".formatted(userProperties, laterResource);
    }
}
