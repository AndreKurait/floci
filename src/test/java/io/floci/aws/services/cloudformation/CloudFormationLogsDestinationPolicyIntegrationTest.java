package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsCrossAccountService;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.LogsDestinationFixture;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.model.Destination;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A new access policy of a logical destination, put directly or by a stack, grants to accounts or to everybody under a
 * condition. One that names a role, stored before Floci asked for that, stays while it is not changed.
 */
@QuarkusTest
@Timeout(120)
class CloudFormationLogsDestinationPolicyIntegrationTest {

    private static final String NAME = "guarded";
    private static final String PARTNER = "111122223333";
    private static final String ROLE = "arn:aws:iam::" + PARTNER + ":role/sender";
    private static final String TO_ACCOUNT = allow("{\"AWS\":\"" + PARTNER + "\"}", "");
    private static final String TO_ROLE = allow("{\"AWS\":\"" + ROLE + "\"}", "");
    private static final String GRAMMAR = "Error occurred while parsing accessPolicy. Please check if the accessPolicy "
            + "has been constructed correctly using IAM grammar.";
    private static final String NO_ACCOUNT = "Principal section of policy contains ARN instead of account ID: ";

    @Inject
    CloudFormationService cloudFormation;

    @Inject
    CloudWatchLogsCrossAccountService destinations;

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("destination-policy", account.id());

    private LogsDestinationFixture logs;

    @BeforeEach
    void makeTarget() {
        logs = new LogsDestinationFixture(account, account);
    }

    @Test
    void aGrantToEverybodyNeedsACondition() {
        logs.grant(logs.putDestination(NAME), PARTNER);
        List<Destination> before = destinations();

        for (String principal : List.of("\"*\"", "{\"AWS\":\"*\"}", "{\"AWS\":[\"" + PARTNER + "\",\"*\"]}")) {
            assertRefused(GRAMMAR, allow(principal, ""));
            assertRefused(GRAMMAR, allow(principal, ",\"Condition\":{}"));
        }

        assertEquals(before, destinations());
    }

    @Test
    void aGrantNamesAnAccountAndNobodyInIt() {
        logs.grant(logs.putDestination(NAME), PARTNER);
        List<Destination> before = destinations();

        for (String arn : List.of(ROLE, "arn:aws:iam::" + PARTNER + ":user/sender",
                "arn:aws:sts::" + PARTNER + ":assumed-role/sender/session")) {
            assertRefused(NO_ACCOUNT + arn, allow("{\"AWS\":\"" + arn + "\"}", ""));
            assertRefused(NO_ACCOUNT + arn, allow("{\"AWS\":[\"" + PARTNER + "\",\"" + arn + "\"]}", ""));
        }

        assertEquals(before, destinations());
    }

    @Test
    void accountsAndAnOrganizationAreTaken() {
        logs.putDestination(NAME);

        for (String policy : List.of(TO_ACCOUNT, allow("{\"AWS\":\"arn:aws:iam::" + PARTNER + ":root\"}", ""),
                allow("\"*\"", ",\"Condition\":{\"StringEquals\":{\"aws:PrincipalOrgID\":\"o-exampleorgid\"}}"),
                TO_ACCOUNT.replace("[{", "[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                        + "\"Action\":\"logs:PutSubscriptionFilter\",\"Resource\":\"arn:aws:logs:*:*:other\"},{"))) {
            put(policy);

            assertEquals(policy, policy());
        }
    }

    @Test
    void aStackMakesNoDestinationWithAnother() {
        for (String policy : List.of(TO_ROLE, allow("\"*\"", ""))) {
            stack.create(template(policy, "first", ""), "ROLLBACK_COMPLETE");

            assertEquals(List.of(), destinations());
            stack.delete();
        }
    }

    @Test
    void aStackPutsNoOtherInPlaceOfTheOneThatIsThere() {
        stackOfAnEarlierVersion();

        stack.update(template(allow("\"*\"", ""), "second", ""), "UPDATE_ROLLBACK_COMPLETE");

        String reason = stack.reasonOf(stack.name(), "Destination");
        assertTrue(reason.contains(GRAMMAR), reason);
        assertStands("first");
    }

    @Test
    void anUpdateOfAnotherSettingLeavesItAsItIs() {
        stackOfAnEarlierVersion();

        stack.updateWithoutRollback(template(TO_ROLE, "second", CfnStackWaits.failingResourceAfter("Destination")),
                "UPDATE_FAILED");
        assertStands("second");
        stack.updateWithoutRollback(template(TO_ROLE, "third", ""), "UPDATE_COMPLETE");

        assertStands("third");
    }

    @Test
    void aFailedUpdateGoesBackToIt() {
        stackOfAnEarlierVersion();

        stack.update(template(TO_ACCOUNT, "second", CfnStackWaits.failingResourceAfter("Destination")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertStands("first");
    }

    @Test
    void rollbackStackGoesBackToIt() {
        stackOfAnEarlierVersion();
        stack.updateWithoutRollback(template(TO_ACCOUNT, "second", CfnStackWaits.failingResourceAfter("Destination")),
                "UPDATE_FAILED");
        assertEquals(TO_ACCOUNT, policy());

        stack.rollBack();

        assertStands("first");
    }

    /** A stack whose destination has the policy that names a role, as an earlier version deployed it. */
    private void stackOfAnEarlierVersion() {
        stack.create(template(TO_ACCOUNT, "first", ""));
        RequestScopes.runAs(account.id(), () -> {
            cloudFormation.describeStacks(stack.name(), Region.US_EAST_1.id()).getFirst()
                    .setTemplateBody(template(TO_ROLE, "first", ""));
            destinations.putDestinationWithPolicy(NAME, logs.targetArn, logs.roleArn, TO_ROLE, null,
                    Region.US_EAST_1.id());
        });
        assertStands("first");
    }

    /** The destination has the policy that names a role, and this tag. */
    private void assertStands(String stage) {
        assertEquals(TO_ROLE, policy());
        assertEquals(Map.of("stage", stage), logs.receiver.listTagsForResource(request -> request
                .resourceArn(destinations().getFirst().arn())).tags());
    }

    private void assertRefused(String message, String policy) {
        AwsSdkErrors.assertAwsError("InvalidParameterException", 400, message, () -> put(policy));
    }

    private void put(String policy) {
        logs.receiver.putDestinationPolicy(request -> request.destinationName(NAME).accessPolicy(policy));
    }

    private String policy() {
        return destinations().getFirst().accessPolicy();
    }

    private List<Destination> destinations() {
        return logs.receiver.describeDestinations().destinations();
    }

    private String template(String policy, String stage, String more) {
        return """
                {"Resources": {"Destination": {"Type": "AWS::Logs::Destination", "Properties": {
                  "DestinationName": "%s", "RoleArn": "%s", "TargetArn": "%s", "DestinationPolicy": "%s",
                  "Tags": [{"Key": "stage", "Value": "%s"}]}}%s}}"""
                .formatted(NAME, logs.roleArn, logs.targetArn, policy.replace("\"", "\\\""), stage, more);
    }

    private static String allow(String principal, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal
                + ",\"Action\":\"logs:PutSubscriptionFilter\",\"Resource\":\"*\"" + condition + "}]}";
    }
}
