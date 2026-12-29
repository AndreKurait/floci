package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.NestedTemplates;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A queue, a topic and a role for which one stack has two policies, as {@link
 * CloudFormationPoliciesOfOneTargetIntegrationTest} has a bucket. Each of the policies can be for several targets.
 */
@QuarkusTest
class CloudFormationSharedPolicyTargetsIntegrationTest {

    private static final String LAST_APPLIED = "Last applied policy cannot be deleted. Please delete other policies "
            + "applied to this resource before deleting the last applied policy. See "
            + "https://repost.aws/knowledge-center/cloudformation-delete-policy-error";
    private static final Pattern SID = Pattern.compile("\"Sid\": ?\"(?!__)(\\w+)\"");
    private static final String TARGETS = """
            "Queue%1$d": {"Type": "AWS::SQS::Queue"}, "Topic%1$d": {"Type": "AWS::SNS::Topic"},
            "Role%1$d": {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": {
              "Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                "Principal": {"Service": "lambda.amazonaws.com"}}]}}}""";
    private static final String DOCUMENT = """
            {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Deny", %s "Action": "%s",
              "Resource": "*"}]}""";
    private static final String EVERYONE = "\"Principal\": \"*\",";
    private static final List<String> NAMES = List.of("First", "Second", "New");
    /** A resource that is there whether the policies are or not. */
    private static final String KEPT = """
            "Kept": {"Type": "AWS::CloudFormation::WaitConditionHandle"}""";

    /** It has the targets, which outlive the policies and show what is left on them. */
    @RegisterExtension
    final CfnTestStack owner = new CfnTestStack("cfn-shared-targets-owner");
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-shared-targets");

    private final List<String> hosted = new ArrayList<>();
    private Map<String, String> targets;

    @BeforeEach
    void createTheTargets() {
        owner.create("{\"Resources\": {" + TARGETS.formatted(1) + "," + TARGETS.formatted(2) + "}}");
        targets = owner.resources(owner.name());
    }

    @AfterEach
    void deleteTheTemplates() {
        hosted.forEach(NestedTemplates::delete);
    }

    // Catches: a removal that leaves the target without a policy while the stack still has one for it, and one that
    // leaves the policy on a target that no other resource of the stack has one for.
    @Test
    void thePolicyAppliedLastStaysWhileTheStackHasAnother() {
        stack.create(template(policies("First", "", 1), policies("Second", "First", 1, 2)));
        assertHeld("Second", "Second");

        stack.update(template(policies("First", "", 1)), "UPDATE_COMPLETE");

        assertHeld("Second", "");
        assertLastAppliedRefused("Second", true);
        assertEquals(Set.of("Kept", "FirstQueue", "FirstTopic", "FirstRole", "SecondQueue", "SecondTopic",
                "SecondRole"), stack.resources(stack.name()).keySet());

        CfnStackWaits.deleteStack(stack.name());
        assertHeld("", "");
    }

    @Test
    void theOlderPolicyGoesWithoutTheNewerOne() {
        stack.create(template(policies("First", "", 1, 2), policies("Second", "First", 1)));
        assertHeld("Second", "First");

        stack.update(template(policies("Second", "", 1)), "UPDATE_COMPLETE");

        assertHeld("Second", "");
        assertLastAppliedRefused("First", false);
    }

    // Catches: two that go together where the one applied last is refused, or keeps its policy on the target.
    @Test
    void bothPoliciesGoInOneUpdateAndWithTheStack() {
        String both = template(policies("First", "", 1), policies("Second", "First", 1, 2));
        stack.create(both);

        stack.update(template(), "UPDATE_COMPLETE");
        assertHeld("", "");
        assertLastAppliedRefused("Second", false);
        assertEquals(Set.of("Kept"), stack.resources(stack.name()).keySet());

        stack.update(both, "UPDATE_COMPLETE");
        assertHeld("Second", "Second");
        CfnStackWaits.deleteStack(stack.name());
        assertHeld("", "");
    }

    // Catches: a target without a policy once the resource whose policy it has no longer lists it.
    @Test
    void aTargetThatLeavesTheListKeepsItsPolicyWhileTheStackHasAnother() {
        stack.create(template(policies("First", "", 1), policies("Second", "First", 1, 2)));

        stack.update(template(policies("First", "", 1), policies("Second", "First", 2)), "UPDATE_COMPLETE");
        assertHeld("Second", "Second");

        stack.update(template(policies("Second", "", 2)), "UPDATE_COMPLETE");
        assertHeld("", "Second");
    }

    // Catches: a rollback that stops at the policy one of the two had, not at what the target had.
    @Test
    void aFailedUpdateLeavesThePolicyTheTargetHad() {
        stack.create(template(policies("First", "", 1), policies("Second", "First", 1)));

        stack.update(template(policies("First", "", 1).replace("\"Deny\"", "\"Allow\""),
                policies("Second", "First", 1, 2).replace("\"Deny\"", "\"Allow\"")
                        + CfnStackWaits.failingResourceAfter("SecondQueue").replace("\"SecondQueue\"",
                        "[\"SecondQueue\", \"SecondTopic\", \"SecondRole\"]")), "UPDATE_ROLLBACK_COMPLETE");

        assertHeld("Second", "");
        assertEquals(List.of(true, true, true), documents(1).map(policy -> policy.contains("\"Deny\"")).toList());
    }

    // Catches: the policy of a new resource that stays once its update is rolled back, on a target that had one which
    // no resource wrote any more, or none, while the stack has another for it.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedNewPolicyLeavesTheOneAnotherResourceLeftThere(boolean disableRollback) {
        stack.create(template(policies("First", "", 1), policies("Second", "First", 1, 2)));
        String[] stable = {policies("First", "", 1), policies("Second", "First", 2)};
        stack.update(template(stable), "UPDATE_COMPLETE");
        assertHeld("Second", "Second");

        fail(template(stable[0], stable[1], policies("New", "Second", 1), failingAfter("New")), disableRollback);
        if (disableRollback) {
            assertHeld("New", "Second");
            stack.rollBack();
        }

        assertHeld("Second", "Second");
        assertLastAppliedRefused("New", false);
        assertEquals(7, stack.resources(stack.name()).size());
    }

    @ParameterizedTest
    @CsvSource({"ByHand, true", "ByHand, false", "'', true", "'', false"})
    void aFailedNewPolicyLeavesWhatWasPutByHand(String byHand, boolean disableRollback) {
        stack.create(template(state("a - -")));
        putByHand(byHand);

        fail("a - n", disableRollback, "New");
        if (disableRollback) {
            assertHeld("n", "");
            fail("a - m", true, "New");
            assertHeld("m", "");
            stack.rollBack();
        }

        assertHeld(byHand, "");
        assertLastAppliedRefused("New", false);
        assertEquals(4, stack.resources(stack.name()).size());
    }

    // Catches: a target that keeps a policy of the failed updates once RollbackStack went back, or has that of the
    // resource that went back where it had another one before.
    @ParameterizedTest
    @CsvSource({
        "a - -, a - n, a - m, a",
        "a - -, a - n, a m n, a",
        "a - -, b - a, '',    a",
        "a - -, b - n, c - n, a",
        "a s -, b s -, '',    s",
        "a s -, b s -, a s -, s",
        "a s -, b t -, '',    s",
        "a s -, a s n, b s m, s"})
    void aTargetHasThePolicyOfTheLastStableStateOnceTheStackWentBack(String stable, String failed, String failedNext,
                                                                     String expected) {
        stack.create(template(state(stable)));
        fail(failed, true, lastOf(failed));
        if (!failedNext.isEmpty()) {
            fail(failedNext, true, lastOf(failedNext));
        }

        stack.rollBack();

        assertHeld(expected, "");
        assertLastAppliedRefused("New", false);
        assertEquals(1 + 3 * state(stable).length, stack.resources(stack.name()).size());
        stack.update(template(state("c - -")), "UPDATE_COMPLETE");
        assertEquals("c", nameOf(documents(1).findFirst().orElseThrow()));
    }

    @Test
    void aTargetThatTheNewPolicyLeftBeforeTheStackWentBackHasWhatItHad() {
        stack.create(template(policies("First", "", 1)));
        fail(template(policies("First", "", 1), policies("New", "First", 1), failingAfter("New")), true);
        fail(template(policies("First", "", 1), policies("New", "First", 2), failingAfter("New")), true);
        assertHeld("New", "New");

        stack.rollBack();

        assertHeld("First", "");
        assertEquals(4, stack.resources(stack.name()).size());
    }

    // Catches: a target that a policy took in the failed update, and that keeps it or has none as the policy goes back.
    @ParameterizedTest
    @ValueSource(strings = {"Second", "ByHand"})
    void aTargetThatAPolicyTookInTheFailedUpdateHasWhatItHad(String had) {
        String second = policies("Second", "", "Second".equals(had) ? 1 : 2);
        stack.create(template(policies("First", "Second", 2), second));
        if ("ByHand".equals(had)) {
            putByHand(had);
        }

        fail(template(policies("First", "Second", 1, 2), second, failingAfter("First")), true);
        assertHeld("First", "First");
        stack.rollBack();

        assertHeld(had, "First");
        assertLastAppliedRefused("First", false);
    }

    // Catches: the same in a nested stack, whose own update got through before that of its root failed.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTargetOfANestedStackHasItsPolicyAgainOnceTheRootWentBack(boolean disableRollback) {
        stack.create(template(nested(template(state("a s -")))));

        fail(template(nested(template(state("b s n"))), CfnStackWaits.failingResourceAfter("Child")
                .replaceFirst("^\\s*,", "")), disableRollback);
        if (disableRollback) {
            assertHeld("n", "");
            stack.rollBack();
        }

        assertHeld("s", "");
        assertEquals(7, stack.resources(stack.resources(stack.name()).get("Child")).size());
    }

    /** A nested stack with this template, at a URL of its own, as the stack reads the one it goes back to again. */
    private String nested(String template) {
        String bucket = stack.name() + "-" + hosted.size();
        hosted.add(bucket);
        return """
                "Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {"TemplateURL": "%s"}}""".formatted(
                NestedTemplates.host(bucket, template));
    }

    private static String lastOf(String sids) {
        return NAMES.get(sids.endsWith("-") ? sids.contains(" - ") ? 0 : 1 : 2);
    }

    /** The policies of a queue, a topic and a role, named after {@code name}, for the targets with these numbers. */
    private String policies(String name, String after, int... numbers) {
        String dependsOn = after.isEmpty() ? "" : "\"DependsOn\": \"" + after + "%s\",";
        return """
                "%1$sQueue": {"Type": "AWS::SQS::QueuePolicy", %2$s "Properties": {"Queues": [%3$s],
                  "PolicyDocument": %4$s}},
                "%1$sTopic": {"Type": "AWS::SNS::TopicPolicy", %5$s "Properties": {"Topics": [%6$s],
                  "PolicyDocument": %7$s}},
                "%1$sRole": {"Type": "AWS::IAM::Policy", %8$s "Properties": {"Roles": [%9$s],
                  "PolicyName": "shared", "PolicyDocument": %10$s}}""".formatted(name,
                dependsOn.formatted("Queue"), ids("Queue", numbers),
                DOCUMENT.formatted(name, EVERYONE, "sqs:SendMessage"),
                dependsOn.formatted("Topic"), ids("Topic", numbers), DOCUMENT.formatted(name, EVERYONE, "sns:Publish"),
                dependsOn.formatted("Role"), ids("Role", numbers),
                DOCUMENT.formatted(name, "", "s3:ListAllMyBuckets"));
    }

    private String ids(String kind, int... numbers) {
        return IntStream.of(numbers).mapToObj(number -> "\"" + targets.get(kind + number) + "\"")
                .collect(Collectors.joining(","));
    }

    private static String template(String... policies) {
        return "{\"Resources\": {" + String.join(",", Stream.concat(Stream.of(KEPT), Stream.of(policies)).toList())
                + "}}";
    }

    /** The name of the policies that the first queue, topic and role have, and that of the second ones, or none. */
    private void assertHeld(String first, String second) {
        assertEquals(List.of(first, first, first), documents(1).map(policy -> nameOf(policy)).toList());
        assertEquals(List.of(second, second, second), documents(2).map(policy -> nameOf(policy)).toList());
    }

    /** A topic without a policy of a stack has the default one. */
    private static String nameOf(String policy) {
        Matcher sid = SID.matcher(policy);
        return sid.find() ? sid.group(1) : "";
    }

    private Stream<String> documents(int number) {
        return Stream.of(
                stack.client(SqsClient.builder()).getQueueAttributes(request -> request
                                .queueUrl(targets.get("Queue" + number)).attributeNames(QueueAttributeName.POLICY))
                        .attributes().getOrDefault(QueueAttributeName.POLICY, ""),
                stack.client(SnsClient.builder()).getTopicAttributes(request -> request
                        .topicArn(targets.get("Topic" + number))).attributes().get("Policy"),
                rolePolicy(targets.get("Role" + number)));
    }

    private String rolePolicy(String role) {
        try {
            return URLDecoder.decode(stack.client(IamClient.builder()).getRolePolicy(request -> request.roleName(role)
                    .policyName("shared")).policyDocument(), StandardCharsets.UTF_8);
        } catch (NoSuchEntityException none) {
            return "";
        }
    }

    private void assertLastAppliedRefused(String name, boolean refused) {
        for (String kind : List.of("Queue", "Topic", "Role")) {
            assertEquals(refused ? List.of(LAST_APPLIED) : List.of(), failedDeletesOf(name + kind), kind);
        }
    }

    private List<String> failedDeletesOf(String logicalId) {
        return stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .filter(event -> logicalId.equals(event.logicalResourceId())
                        && event.resourceStatus() == ResourceStatus.DELETE_FAILED)
                .map(StackEvent::resourceStatusReason).toList();
    }

    /**
     * The policies with the Sids of First, Second and New for the first targets, each after the one before it, and none
     * for a dash.
     */
    private String[] state(String sids) {
        List<String> policies = new ArrayList<>();
        String after = "";
        for (int i = 0; i < NAMES.size(); i++) {
            String sid = sids.split(" ")[i];
            if (!"-".equals(sid)) {
                policies.add(policies(NAMES.get(i), after, 1)
                        .replace("\"Sid\": \"" + NAMES.get(i), "\"Sid\": \"" + sid));
                after = NAMES.get(i);
            }
        }
        return policies.toArray(String[]::new);
    }

    /** A resource that fails once the policies with these names are written. */
    private static String failingAfter(String... names) {
        return CfnStackWaits.failingResourceAfter("Kept").replaceFirst("^\\s*,", "").replace("\"Kept\"",
                Stream.of(names).flatMap(name -> Stream.of("Queue", "Topic", "Role")
                        .map(kind -> "\"" + name + kind + "\"")).collect(Collectors.joining(",", "[", "]")));
    }

    /** Ends as it is with {@code disableRollback}, and goes back at once without it. */
    private void fail(String template, boolean disableRollback) {
        if (disableRollback) {
            stack.updateWithoutRollback(template, "UPDATE_FAILED");
        } else {
            stack.update(template, "UPDATE_ROLLBACK_COMPLETE");
        }
    }

    /** The same update with the policies of {@code sids}, and one that fails after them. */
    private void fail(String sids, boolean disableRollback, String... after) {
        fail(template(Stream.concat(Stream.of(state(sids)), Stream.of(failingAfter(after))).toArray(String[]::new)),
                disableRollback);
    }

    private void putByHand(String sid) {
        stack.client(SqsClient.builder()).setQueueAttributes(request -> request.queueUrl(targets.get("Queue1"))
                .attributes(Map.of(QueueAttributeName.POLICY,
                        sid.isEmpty() ? "" : DOCUMENT.formatted(sid, EVERYONE, "sqs:SendMessage"))));
        stack.client(SnsClient.builder()).setTopicAttributes(request -> request.topicArn(targets.get("Topic1"))
                .attributeName("Policy").attributeValue(
                        sid.isEmpty() ? "" : DOCUMENT.formatted(sid, EVERYONE, "sns:Publish")));
        IamClient iam = stack.client(IamClient.builder());
        if (sid.isEmpty()) {
            iam.deleteRolePolicy(request -> request.roleName(targets.get("Role1")).policyName("shared"));
        } else {
            iam.putRolePolicy(request -> request.roleName(targets.get("Role1")).policyName("shared")
                    .policyDocument(DOCUMENT.formatted(sid, "", "s3:ListAllMyBuckets")));
        }
    }
}
