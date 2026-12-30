package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetStatus;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.cloudformation.model.UpdateStackRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Updates of a stack with a stack policy (CloudFormation User Guide, "Prevent updates to stack resources"): what the
 * policy does not allow fails and rolls back, and a policy given for one update takes the stack's place for that one.
 */
@QuarkusTest
class CloudFormationStackPolicyUpdateIntegrationTest {

    private static final String ALLOW_ALL = """
            {"Statement": [{"Effect": "Allow", "Action": "Update:*", "Principal": "*", "Resource": "*"}]}""";
    private static final String SKIPPED = "UPDATE_COMPLETE Resource skipped during UpdateRollback";
    private static final String NOT_ALLOWED = "UPDATE_FAILED Action not allowed by stack policy";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-stack-policy");

    @Test
    void aDeniedModificationFailsAndRollsBackUntilOneUpdateOverridesThePolicy() {
        String policy = deny("Update:Modify", "LogicalResourceId/Kept");
        stack.create(template("one", "one"));
        setPolicy(policy);
        stack.update(template("one", "two"), "UPDATE_COMPLETE");

        String denied = denied("Update:Modify", "LogicalResourceId/Kept");
        stack.update(template("two", "three"), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("UPDATE_FAILED " + denied, SKIPPED), eventsOfTheUpdate("Kept"));
        assertEquals("one", value("Kept"));
        assertEquals("two", value("Free"));

        update("UPDATE_COMPLETE", r -> r.templateBody(template("two", "three")).stackPolicyDuringUpdateBody(ALLOW_ALL));
        assertEquals("two", value("Kept"));
        assertEquals("three", value("Free"));
        assertEquals(policy, storedPolicy());

        stack.update(template("three", "three"), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("UPDATE_FAILED " + denied, SKIPPED), eventsOfTheUpdate("Kept"));
        assertEquals("two", value("Kept"));
    }

    @Test
    void aPolicyDenyingReplacementAllowsAChangeInPlace() {
        stack.create(template("one", "one"));
        String original = CfnRequests.physicalIdUnauthenticated(stack.name(), "Kept");
        setPolicy(deny("Update:Replace", "LogicalResourceId/Kept"));

        stack.update(template("two", "one"), "UPDATE_COMPLETE");
        assertEquals("two", value("Kept"));

        String renamed = template("two", "one").replace("-kept", "-renamed");
        stack.update(renamed, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("UPDATE_FAILED " + denied("Update:Replace", "LogicalResourceId/Kept"), SKIPPED),
                eventsOfTheUpdate("Kept"));
        assertEquals(original, CfnRequests.physicalIdUnauthenticated(stack.name(), "Kept"));

        update("UPDATE_COMPLETE", r -> r.templateBody(renamed).stackPolicyDuringUpdateBody(ALLOW_ALL));
        assertNotEquals(original, CfnRequests.physicalIdUnauthenticated(stack.name(), "Kept"));
    }

    /** The policy protects the resource the stack has, whatever type the update's template gives its logical ID. */
    @Test
    void aPolicyOnATypeKeepsAResourceWhoseLogicalIdGetsAnotherType() {
        stack.create(template("one", "one"));
        setPolicy(denyType("Update:Replace", "AWS::SSM::Parameter"));
        String queue = template("\"Kept\": {\"Type\": \"AWS::SQS::Queue\"}");

        for (String changed : List.of(queue, parent("two").replace("Child", "Kept"))) {
            stack.update(changed, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of("UPDATE_FAILED " + denied("Update:Replace", "*"), SKIPPED), eventsOfTheUpdate("Kept"));
            assertEquals("one", value("Kept"));
        }

        update("UPDATE_COMPLETE", r -> r.templateBody(queue).stackPolicyDuringUpdateBody(ALLOW_ALL));
        assertEquals("AWS::SQS::Queue", cloudFormation().describeStackResource(r -> r.stackName(stack.name())
                .logicalResourceId("Kept")).stackResourceDetail().resourceType());
    }

    /** A denied removal is the stack's failure, and nothing the same update changes is touched. */
    @Test
    void aDeniedRemovalFailsTheUpdateBeforeAnythingIsChanged() {
        String policy = deny("Update:Delete", "*");
        stack.create(template("one", "one"));
        setPolicy(policy);
        String withoutKept = template(parameter("Free", "two"));

        stack.update(withoutKept, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(), eventsOfTheUpdate("Kept"));
        assertEquals(List.of(), eventsOfTheUpdate("Free"));
        assertEquals("UPDATE_ROLLBACK_IN_PROGRESS " + denied("Update:Delete", "*"),
                eventsOfTheUpdate(stack.name()).get(1));
        assertEquals("one", value("Kept"));
        assertEquals("one", value("Free"));

        update("UPDATE_COMPLETE", r -> r.templateBody(withoutKept).stackPolicyDuringUpdateBody(ALLOW_ALL));
        assertEquals(List.of("Free"), cloudFormation().describeStackResources(r -> r.stackName(stack.name()))
                .stackResources().stream().map(StackResource::logicalResourceId).toList());
    }

    @Test
    void anUpdateDroppingALogicalIdThePolicyNamesIsRefused() {
        stack.create(template("one", "one"));
        setPolicy(deny("Update:Replace", "LogicalResourceId/Kept"));
        int events = events().size();

        AwsSdkErrors.assertAwsError("ValidationError", 400, "Error validating existing stack policy: Unknown logical "
                        + "id 'LogicalResourceId/Kept' in statement {} - stack policies can only be applied to logical "
                        + "ids referenced in the template",
                () -> cloudFormation().updateStack(r -> r.stackName(stack.name())
                        .templateBody(template(parameter("Free", "one")))));

        assertEquals("CREATE_COMPLETE", status());
        assertEquals(events, events().size());
        assertEquals("one", value("Kept"));
    }

    @Test
    void whatThePolicyDoesNotNameIsRefusedInAChangeSetToo() {
        stack.create(template("one", "one"));
        setPolicy("""
                {"Statement": [{"Effect": "Allow", "Action": "Update:*", "Principal": "*",
                  "Resource": "LogicalResourceId/Free"}]}""");

        stack.update(template("one", "two"), "UPDATE_COMPLETE");
        cloudFormation().createChangeSet(r -> r.stackName(stack.name()).changeSetName("both")
                .templateBody(template("two", "three")));
        assertEquals(ChangeSetStatus.CREATE_COMPLETE, cloudFormation().describeChangeSet(r -> r.stackName(stack.name())
                .changeSetName("both")).status());
        cloudFormation().executeChangeSet(r -> r.stackName(stack.name()).changeSetName("both"));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(NOT_ALLOWED, SKIPPED), eventsOfTheUpdate("Kept"));
        assertEquals("one", value("Kept"));
        assertEquals("two", value("Free"));
    }

    /** The policy an update stores holds from the next one on. */
    @Test
    void aNewPolicyDoesNotApplyToTheUpdateThatBringsIt() {
        String denyAll = deny("Update:*", "*");
        stack.create(template("one", "one"));
        update("UPDATE_COMPLETE", r -> r.templateBody(template("two", "one")).stackPolicyBody(denyAll));
        assertEquals("two", value("Kept"));

        update("UPDATE_ROLLBACK_COMPLETE", r -> r.templateBody(template("three", "one")).stackPolicyBody(ALLOW_ALL));
        assertEquals(List.of("UPDATE_FAILED " + denied("Update:*", "*"), SKIPPED), eventsOfTheUpdate("Kept"));
        assertEquals("two", value("Kept"));
        assertEquals(denyAll, storedPolicy());
    }

    @Test
    void aPolicyForOneUpdateIsReadFromS3AndRefusedWhereItIsNone() {
        stack.create(template("one", "one"));
        setPolicy(deny("Update:*", "*"));
        S3Client s3 = stack.client(S3Client.builder());
        s3.createBucket(r -> r.bucket(stack.name()));
        try {
            s3.putObject(r -> r.bucket(stack.name()).key("allow.json"), RequestBody.fromString(ALLOW_ALL));
            String url = "https://s3.us-east-1.amazonaws.com/" + stack.name() + "/allow.json";
            String update = template("two", "one");

            AwsSdkErrors.assertAwsError("ValidationError", 400,
                    "You cannot specify both StackPolicyDuringUpdateURL and StackPolicyDuringUpdateBody",
                    () -> cloudFormation().updateStack(r -> r.stackName(stack.name()).templateBody(update)
                            .stackPolicyDuringUpdateURL(url).stackPolicyDuringUpdateBody(ALLOW_ALL)));
            AwsSdkErrors.assertAwsError("ValidationError", 400,
                    "Error validating stack policy during update: Invalid stack policy",
                    () -> cloudFormation().updateStack(r -> r.stackName(stack.name()).templateBody(update)
                            .stackPolicyDuringUpdateBody("{not json")));
            assertEquals("CREATE_COMPLETE", status());

            update("UPDATE_COMPLETE", r -> r.templateBody(update).stackPolicyDuringUpdateURL(url));
            assertEquals("two", value("Kept"));
        } finally {
            s3.deleteObject(r -> r.bucket(stack.name()).key("allow.json"));
            s3.deleteBucket(r -> r.bucket(stack.name()));
        }
    }

    @Test
    void aPolicyOnTheStackTypeKeepsANestedStackAsItIs() {
        S3Client s3 = stack.client(S3Client.builder());
        s3.createBucket(r -> r.bucket(stack.name()));
        try {
            s3.putObject(r -> r.bucket(stack.name()).key("child.json"), RequestBody.fromString("""
                    {"Parameters": {"Value": {"Type": "String"}}, "Resources": {"Kept": {"Type": "AWS::SSM::Parameter",
                      "Properties": {"Type": "String", "Name": "%s-kept", "Value": {"Ref": "Value"}}}}}"""
                    .formatted(stack.name())));
            stack.create(parent("one"));
            setPolicy(denyType("Update:*", "AWS::CloudFormation::Stack"));

            stack.update(parent("two"), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of("UPDATE_FAILED " + denied("Update:*", "*"), SKIPPED), eventsOfTheUpdate("Child"));
            assertEquals("one", value("Kept"));

            update("UPDATE_COMPLETE", r -> r.templateBody(parent("two")).stackPolicyDuringUpdateBody(ALLOW_ALL));
            assertEquals("two", value("Kept"));
        } finally {
            s3.deleteObject(r -> r.bucket(stack.name()).key("child.json"));
            s3.deleteBucket(r -> r.bucket(stack.name()));
        }
    }

    /** What an update that was paused before had changed goes back, though the next one was denied on it. */
    @Test
    void aRollbackAfterADeniedUpdatePutsBackWhatAPausedOneChanged() {
        stack.create(template("one", "one"));
        String failing = template("two", "one").replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Kept") + "}}");
        update("UPDATE_FAILED", r -> r.templateBody(failing).disableRollback(true));
        assertEquals("two", value("Kept"));

        update("UPDATE_FAILED", r -> r.templateBody(template("three", "two")).disableRollback(true)
                .stackPolicyDuringUpdateBody(deny("Update:*", "*")));
        assertEquals(1, eventsOfTheUpdate("Kept").size() + eventsOfTheUpdate("Free").size());
        assertEquals("two", value("Kept"));
        assertEquals("one", value("Free"));

        cloudFormation().rollbackStack(r -> r.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("one", value("Kept"));
        assertEquals("one", value("Free"));
    }

    private String parent(String value) {
        return """
                {"Resources": {"Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                  "TemplateURL": "https://s3.us-east-1.amazonaws.com/%s/child.json",
                  "Parameters": {"Value": "%s"}}}}}"""
                .formatted(stack.name(), value);
    }

    private String template(String kept, String free) {
        return template(parameter("Kept", kept) + ", " + parameter("Free", free));
    }

    private static String template(String resources) {
        return "{\"Resources\": {" + resources + "}}";
    }

    private String parameter(String logicalId, String value) {
        return """
                "%s": {"Type": "AWS::SSM::Parameter",
                  "Properties": {"Type": "String", "Name": "%s-%s", "Value": "%s"}}"""
                .formatted(logicalId, stack.name(), logicalId.toLowerCase(), value);
    }

    /** A policy that allows every update but {@code action} on {@code resource}. */
    private static String deny(String action, String resource) {
        return """
                {"Statement": [
                  {"Effect": "Allow", "Action": "Update:*", "Principal": "*", "Resource": "*"},
                  {"Effect": "Deny", "Action": "%s", "Principal": "*", "Resource": "%s"}]}"""
                .formatted(action, resource);
    }

    /** A policy that allows every update but {@code action} on the resources of {@code type}. */
    private static String denyType(String action, String type) {
        return """
                {"Statement": [
                  {"Effect": "Allow", "Action": "Update:*", "Principal": "*", "Resource": "*"},
                  {"Effect": "Deny", "Action": "%s", "Principal": "*", "Resource": "*",
                   "Condition": {"StringEquals": {"ResourceType": ["%s"]}}}]}"""
                .formatted(action, type);
    }

    private static String denied(String action, String resource) {
        return "Action denied by stack policy: Statement [#1] does not allow [" + action + "] for resource [" + resource
                + "];";
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }

    private void setPolicy(String policy) {
        cloudFormation().setStackPolicy(r -> r.stackName(stack.name()).stackPolicyBody(policy));
    }

    private String storedPolicy() {
        return cloudFormation().getStackPolicy(r -> r.stackName(stack.name())).stackPolicyBody();
    }

    private void update(String expectedStatus, Consumer<UpdateStackRequest.Builder> request) {
        cloudFormation().updateStack(r -> request.accept(r.stackName(stack.name())));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), expectedStatus);
    }

    private String status() {
        return cloudFormation().describeStacks(r -> r.stackName(stack.name())).stacks().getFirst()
                .stackStatusAsString();
    }

    private String value(String logicalId) {
        return stack.client(SsmClient.builder()).getParameter(r -> r.name(stack.name() + "-" + logicalId.toLowerCase()))
                .parameter().value();
    }

    private List<StackEvent> events() {
        return cloudFormation().describeStackEvents(r -> r.stackName(stack.name())).stackEvents();
    }

    /** The status and reason of each event the last update gave {@code logicalId}, oldest first. */
    private List<String> eventsOfTheUpdate(String logicalId) {
        List<StackEvent> newestFirst = events();
        int start = 0;
        while (!stack.name().equals(newestFirst.get(start).logicalResourceId())
                || !"UPDATE_IN_PROGRESS".equals(newestFirst.get(start).resourceStatusAsString())) {
            start++;
        }
        return newestFirst.subList(0, start + 1).reversed().stream()
                .filter(event -> logicalId.equals(event.logicalResourceId()))
                .map(event -> event.resourceStatusAsString() + " " + event.resourceStatusReason()).toList();
    }
}
