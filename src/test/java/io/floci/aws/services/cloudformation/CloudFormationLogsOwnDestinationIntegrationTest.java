package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.LogsDestinationFixture;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.SubscriptionFilter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A logical destination without an access policy takes no subscription filter from its own account, called directly or
 * through a stack, and one that is there already stays and goes on delivering.
 */
@QuarkusTest
@Timeout(120)
class CloudFormationLogsOwnDestinationIntegrationTest {

    /** The account that a policy lets in here. The destination's own is let in by it as well. */
    private static final String PARTNER = "111122223333";
    private static final String FILTER = """
            {"Resources": {"Filter": {"Type": "AWS::Logs::SubscriptionFilter", "Properties": {
              "FilterName": "filter", "FilterPattern": "%s", "DestinationArn": "%s", "LogGroupName": "%s"}}%s}}""";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("own-destination", account.id());

    private LogsDestinationFixture logs;
    private String arn;

    @BeforeEach
    void makeDestination() {
        logs = new LogsDestinationFixture(account, account);
        arn = logs.putDestination("own");
    }

    @Test
    void aFilterIsTakenOnceTheDestinationHasAnAccessPolicy() {
        CloudWatchLogsException refused = assertThrows(CloudWatchLogsException.class, () -> subscribe(""));
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertEquals(refusal(), refused.awsErrorDetails().errorMessage());
        assertEquals(List.of(), logs.filters());

        logs.grant(arn, PARTNER);
        subscribe("");
        logs.emit("own");

        assertEquals(2, logs.records().size());
        logs.assertDelivered("own", logs.records().getLast());
    }

    @Test
    void aFilterThatIsThereGoesOnDelivering() {
        logs.grant(arn, PARTNER);
        subscribe("");
        makeDestinationAnew();
        List<SubscriptionFilter> before = logs.filters();

        assertThrows(CloudWatchLogsException.class, () -> subscribe("changed"));
        logs.emit("still");

        assertEquals(before, logs.filters());
        logs.assertDelivered("still", logs.records().getLast());
    }

    @Test
    void aStackMakesOneWithADestinationThatHasAnAccessPolicy() {
        stack.create(destinationAndFilter(""), "ROLLBACK_COMPLETE");
        assertEquals(List.of(), logs.filters());
        stack.delete();

        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},\
                "Action":"logs:PutSubscriptionFilter","Resource":"*"}]}""".formatted(PARTNER);
        stack.create(destinationAndFilter(", \"DestinationPolicy\": \"" + policy.replace("\"", "\\\"") + "\""));

        assertEquals(List.of("filter"), logs.filters().stream().map(SubscriptionFilter::filterName).toList());
    }

    @Test
    void aStacksFilterIsChangedOnlyWithAnAccessPolicy() {
        stackOfAnEarlierVersion();

        stack.update(template("second", topic()), "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(stack.reasonOf(stack.name(), "Filter").contains(refusal()));
        assertPattern("first");
        logs.grant(arn, PARTNER);
        stack.update(template("second", ""), "UPDATE_COMPLETE");
        assertPattern("second");
    }

    @Test
    void anUpdateOfSomethingElseLeavesTheFilterAsItIs() {
        stackOfAnEarlierVersion();

        stack.updateWithoutRollback(template("first", topic() + CfnStackWaits.failingResourceAfter("Filter")),
                "UPDATE_FAILED");
        stack.updateWithoutRollback(template("first", topic()), "UPDATE_COMPLETE");

        assertNull(stack.reasonOf(stack.name(), "Filter"));
        assertPattern("first");
    }

    @Test
    void aStackGoesBackToTheFilterOfBefore() {
        logs.grant(arn, PARTNER);
        stack.create(template("first", ""));
        stack.updateWithoutRollback(template("second", CfnStackWaits.failingResourceAfter("Filter")), "UPDATE_FAILED");
        assertPattern("second");
        makeDestinationAnew();

        stack.rollBack();

        assertPattern("first");
    }

    /** A stack with its filter, made while its destination was not asked for an access policy, which it lacks. */
    private void stackOfAnEarlierVersion() {
        logs.grant(arn, PARTNER);
        stack.create(template("first", ""));
        makeDestinationAnew();
    }

    /** The destination under the same ARN, without its access policy. */
    private void makeDestinationAnew() {
        logs.receiver.deleteDestination(request -> request.destinationName("own"));
        assertEquals(arn, logs.putDestination("own"));
        assertNull(logs.receiver.describeDestinations().destinations().getFirst().accessPolicy());
    }

    private void subscribe(String pattern) {
        logs.sender.putSubscriptionFilter(request -> request.logGroupName(LogsDestinationFixture.GROUP)
                .filterName("filter").filterPattern(pattern).destinationArn(arn));
    }

    private void assertPattern(String pattern) {
        assertEquals(List.of(pattern), logs.filters().stream().map(SubscriptionFilter::filterPattern).toList());
    }

    private String refusal() {
        return "User with accountId: " + account.id() + " is not authorized to perform: logs:PutSubscriptionFilter on "
                + "resource: " + arn;
    }

    private String template(String pattern, String more) {
        return FILTER.formatted(pattern, arn, LogsDestinationFixture.GROUP, more);
    }

    private static String topic() {
        return ", \"Topic\": {\"Type\": \"AWS::SNS::Topic\"}";
    }

    private String destinationAndFilter(String policy) {
        return """
                {"Resources": {
                  "Destination": {"Type": "AWS::Logs::Destination", "Properties": {
                    "DestinationName": "stacks", "RoleArn": "%s", "TargetArn": "%s"%s}},
                  "Filter": {"Type": "AWS::Logs::SubscriptionFilter", "Properties": {
                    "FilterName": "filter", "FilterPattern": "", "LogGroupName": "%s",
                    "DestinationArn": {"Fn::GetAtt": ["Destination", "Arn"]}}}}}"""
                .formatted(logs.roleArn, logs.targetArn, policy, LogsDestinationFixture.GROUP);
    }
}
