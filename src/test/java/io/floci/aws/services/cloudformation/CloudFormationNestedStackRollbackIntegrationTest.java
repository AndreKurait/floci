package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Export;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * A nested stack that an update of its parent changed goes back with the parent when that update fails: "rolling back
 * the parent stack will attempt to roll back all the child stacks as well"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-cfn-updating-stacks-continueupdaterollback.html).
 * What the nested stack replaced and removed is there until the root's update is done.
 */
@QuarkusTest
class CloudFormationNestedStackRollbackIntegrationTest {

    private static final String CHILD = """
            {"Parameters": {"Seconds": {"Type": "String"}, "Bucket": {"Type": "String"}},
             "Resources": {
               "Kept": {"Type": "AWS::SQS::Queue", "Properties": {"VisibilityTimeout": {"Ref": "Seconds"}}},
               "Renamed": {"Type": "AWS::SQS::Queue", "Properties": {
                 "QueueName": {"Fn::Sub": "${AWS::StackName}-%1$s"}}},
               "%2$s": {"Type": "AWS::SQS::Queue"},
               "Inner": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                 "TemplateURL": {"Fn::Sub": "http://localhost/${Bucket}/inner.json"}, "Parameters": {"Value": "%1$s"}}}},
             "Outputs": {"Queue": {"Value": {"Ref": "Renamed"},
               "Export": {"Name": {"Fn::Sub": "${AWS::StackName}-%1$s"}}}}}""";
    private static final String PARAMETER = """
            {"Parameters": {"Value": {"Type": "String"}},
             "Resources": {"Parameter": {"Type": "AWS::SSM::Parameter", "Properties": {
               "Type": "String", "Name": {"Fn::Sub": "/${AWS::StackName}"}, "Value": {"Ref": "Value"}}}%s}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("nested-rollback");

    @InjectSpy
    SsmService ssmService;

    private CloudFormationClient cloudFormation;
    private S3Client s3;
    private String bucket;

    private enum Way { AGAIN, SKIP, FORCE }

    @BeforeEach
    void makeTheBucket() {
        cloudFormation = stack.client(CloudFormationClient.builder());
        s3 = stack.client(S3Client.builder());
        bucket = stack.name() + "-templates";
        s3.createBucket(request -> request.bucket(bucket));
    }

    @AfterEach
    void restoreTheService() {
        reset(ssmService);
    }

    @Test
    void aFailedUpdateGivesTheNestedStacksBackWhatTheyHad() {
        put("inner.json", PARAMETER.formatted(""));
        put("one.json", CHILD.formatted("one", "Dropped"));
        put("two.json", CHILD.formatted("two", "Added"));
        stack.create(root("one.json", 10, ""));
        String child = nested(stack.name(), "Child");
        String inner = nested(child, "Inner");
        List<String> before = deployment(child, inner);
        String reader = parameter(stack.name() + "-reader");

        stack.update(root("two.json", 20, CfnStackWaits.failingResourceAfter("Reader")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("UPDATE_ROLLBACK_COMPLETE", status(child));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status(inner));
        assertEquals(before, deployment(child, inner));
        assertEquals(reader, parameter(stack.name() + "-reader"));
        assertEquals("one", parameter(name(inner)));
        assertEquals(List.of("CREATE_IN_PROGRESS", "CREATE_COMPLETE", "UPDATE_IN_PROGRESS",
                        "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS", "UPDATE_ROLLBACK_IN_PROGRESS",
                        "UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS", "UPDATE_ROLLBACK_COMPLETE"),
                ownEvents(child).stream().map(StackEvent::resourceStatusAsString).toList());
        assertFalse(events(child).stream().anyMatch(event -> "Dropped".equals(event.logicalResourceId())
                && event.resourceStatusAsString().startsWith("DELETE")), "the queue was never deleted");

        // The stacks take the update once nothing fails it.
        stack.update(root("two.json", 20, ""), "UPDATE_COMPLETE");
        assertEquals("two", parameter(name(inner)));
    }

    @Test
    void aNestedStackCleansUpOnceItsRootIsDone() {
        put("inner.json", PARAMETER.formatted(""));
        put("one.json", CHILD.formatted("one", "Dropped"));
        put("two.json", CHILD.formatted("two", "Added"));
        stack.create(root("one.json", 10, ""));
        String child = nested(stack.name(), "Child");
        Map<String, String> before = resources(child);

        stack.update(root("two.json", 20, ""), "UPDATE_COMPLETE");

        assertEquals("UPDATE_COMPLETE", status(child));
        assertEquals("UPDATE_COMPLETE", status(nested(child, "Inner")));
        List<String> queues = queues();
        assertFalse(queues.contains(before.get("Dropped")), queues.toString());
        assertFalse(queues.contains(before.get("Renamed")), queues.toString());
        assertEquals(3, queues.size(), queues.toString());
        Instant rootDone = ownEvents(stack.name()).stream()
                .filter(event -> "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS".equals(event.resourceStatusAsString()))
                .findFirst().orElseThrow().timestamp();
        List<StackEvent> deletes = events(child).stream()
                .filter(event -> event.resourceStatusAsString().startsWith("DELETE")).toList();
        assertEquals(4, deletes.size(), deletes.toString());
        assertTrue(deletes.stream().allMatch(event -> event.timestamp().isAfter(rootDone)), deletes.toString());
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aNestedRollbackThatFailedIsContinuedWithItsRoot(Way way) {
        put("child.json", PARAMETER.formatted(""));
        stack.create(parent("one", ""));
        String child = nested(stack.name(), "Child");
        failRestoringOnce(name(child));
        Stack failed = stack.update(parent("two", CfnStackWaits.failingResourceAfter("Child")),
                "UPDATE_ROLLBACK_FAILED");
        assertTrue(failed.stackStatusReason().contains("[Child]"), failed.stackStatusReason());
        assertEquals("UPDATE_ROLLBACK_FAILED", status(child));
        assertEquals("two", parameter(name(child)));

        cloudFormation.continueUpdateRollback(request -> {
            request.stackName(stack.name());
            if (way == Way.FORCE) {
                request.forceRollback(true);
            } else if (way == Way.SKIP) {
                request.resourcesToSkip(name(child) + ".Parameter");
            }
        });

        Stack continued = CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status(child));
        assertEquals(way == Way.AGAIN ? "one" : "two", parameter(name(child)));
        assertEquals(way != Way.AGAIN, events(child).stream()
                .anyMatch(event -> "Resource skipped during UpdateRollback".equals(event.resourceStatusReason())));
        assertEquals(way == Way.FORCE, continued.stackStatusReason() != null
                && continued.stackStatusReason().startsWith("One or more resources were skipped"));
    }

    @Test
    void aSkipHasToNameWhatFailedInTheNestedStack() {
        put("child.json", PARAMETER.formatted(""));
        stack.create(parent("one", ""));
        String child = nested(stack.name(), "Child");
        failRestoringOnce(name(child));
        stack.update(parent("two", CfnStackWaits.failingResourceAfter("Child")), "UPDATE_ROLLBACK_FAILED");

        assertSkipRefused("Child", "Resource Child can only be skipped when its nested stack is in"
                + " DELETE_IN_PROGRESS, DELETE_COMPLETE or DELETE_FAILED state");
        assertSkipRefused(name(child) + ".Other",
                "Resources with logicalIds [Other] do not belong to stack " + name(child));
        assertSkipRefused("another.Parameter", "Stack [another] does not exist");
        assertEquals("two", parameter(name(child)));

        cloudFormation.continueUpdateRollback(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("one", parameter(name(child)));
    }

    @Test
    void theRootSaysSoWhenANestedStackCannotUndoItsOwnFailedUpdate() {
        put("child.json", PARAMETER.formatted(""));
        stack.create(parent("one", ""));
        String child = nested(stack.name(), "Child");
        put("child.json", PARAMETER.formatted(CfnStackWaits.failingResourceAfter("Parameter")));
        failRestoringOnce(name(child));

        Stack failed = stack.update(parent("two", ""), "UPDATE_ROLLBACK_FAILED");

        assertTrue(failed.stackStatusReason().contains("[Child]"), failed.stackStatusReason());
        assertEquals("UPDATE_ROLLBACK_FAILED", status(child));
        cloudFormation.continueUpdateRollback(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status(child));
        assertEquals("one", parameter(name(child)));
    }

    private void assertSkipRefused(String skip, String reason) {
        cloudFormation.continueUpdateRollback(request -> request.stackName(stack.name()).resourcesToSkip(skip));
        Stack refused = CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_FAILED");
        assertEquals(reason, refused.stackStatusReason());
    }

    private void failRestoringOnce(String child) {
        doThrow(new AwsException("InternalServerError", "simulated restore failure", 500)).doCallRealMethod()
                .when(ssmService).restoreParameter(eq("/" + child), eq("one"), any(), any(), any(), any(), any(), any(),
                        any(), anyString());
    }

    private String root(String template, int seconds, String more) {
        return """
                {"Resources": {
                  "Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                    "TemplateURL": "http://localhost/%s/%s", "Parameters": {"Seconds": "%d", "Bucket": "%1$s"}}},
                  "Reader": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String",
                    "Name": {"Fn::Sub": "/${AWS::StackName}-reader"},
                    "Value": {"Fn::GetAtt": ["Child", "Outputs.Queue"]}}}%s}}""".formatted(bucket, template, seconds, more);
    }

    private String parent(String value, String more) {
        return """
                {"Resources": {"Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                  "TemplateURL": "http://localhost/%s/child.json", "Parameters": {"Value": "%s"}}}%s}}"""
                .formatted(bucket, value, more);
    }

    /** What the two nested stacks are deployed as, and what the services hold of the first one's resources. */
    private List<String> deployment(String child, String inner) {
        List<String> deployment = new ArrayList<>();
        for (String nested : List.of(child, inner)) {
            Stack described = describe(nested);
            deployment.add(described.parameters() + " " + described.outputs());
            deployment.add(cloudFormation.getTemplate(request -> request.stackName(nested)).templateBody());
            deployment.add(resources(nested).toString());
        }
        deployment.add(queues().toString());
        deployment.add(cloudFormation.listExports(request -> { }).exports().stream()
                .filter(export -> child.equals(export.exportingStackId()))
                .collect(Collectors.toMap(Export::name, Export::value)).toString());
        deployment.add(stack.client(SqsClient.builder()).getQueueAttributes(request -> request
                .queueUrl(resources(child).get("Kept")).attributeNames(QueueAttributeName.VISIBILITY_TIMEOUT))
                .attributes().toString());
        return deployment;
    }

    private void put(String key, String template) {
        s3.putObject(request -> request.bucket(bucket).key(key), RequestBody.fromString(template));
    }

    private String nested(String parent, String logicalId) {
        return resources(parent).get(logicalId);
    }

    private Map<String, String> resources(String stackName) {
        return cloudFormation.describeStackResources(request -> request.stackName(stackName)).stackResources().stream()
                .collect(Collectors.toMap(StackResource::logicalResourceId, StackResource::physicalResourceId));
    }

    private Stack describe(String stackName) {
        return cloudFormation.describeStacks(request -> request.stackName(stackName)).stacks().getFirst();
    }

    private String status(String stackName) {
        return describe(stackName).stackStatusAsString();
    }

    private String name(String stackId) {
        return describe(stackId).stackName();
    }

    private String parameter(String name) {
        return stack.client(SsmClient.builder()).getParameter(request -> request.name("/" + name)).parameter().value();
    }

    /** Those of this test's stacks. */
    private List<String> queues() {
        return stack.client(SqsClient.builder()).listQueues(request -> request.queueNamePrefix(stack.name())).queueUrls()
                .stream().sorted().toList();
    }

    /** The stack's events, the first one first. */
    private List<StackEvent> events(String stackName) {
        List<StackEvent> events = new ArrayList<>(cloudFormation.describeStackEventsPaginator(
                request -> request.stackName(stackName)).stackEvents().stream().toList());
        Collections.reverse(events);
        return events;
    }

    private List<StackEvent> ownEvents(String stackName) {
        return events(stackName).stream().filter(event -> event.stackId().equals(event.physicalResourceId())).toList();
    }
}
