package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackOperation;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StackInstancesTest {

    private static final String STACK_ID = "arn:aws:cloudformation:us-east-1:000000000000:stack/one/1";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final Stack stack = new Stack();
    private final Instance instance = new Instance();

    @BeforeEach
    void aStackAndAnInstanceItMade() {
        stack.setStackId(STACK_ID);
        stack.setStackName("one");
        stack.setStatus("CREATE_COMPLETE");
        instance.setInstanceId("i-1");
        instance.setLaunchTime(START);
        tag("aws:cloudformation:stack-id", STACK_ID);
        tag("aws:cloudformation:logical-id", "Box");
    }

    @ParameterizedTest
    @CsvSource({
            "AWS::EC2::Instance, i-1, true",
            "AWS::EC2::Instance, i-2, false",
            "AWS::EC2::Instance, fleet, false",
            "AWS::AutoScaling::AutoScalingGroup, fleet, true",
            "AWS::AutoScaling::AutoScalingGroup, other, false",
            "AWS::AutoScaling::AutoScalingGroup, i-1, false",
            "AWS::SNS::Topic, i-1, false",
            "AWS::SNS::Topic, fleet, false",
            "AWS::EC2::Instance, , false"
    })
    void aStackThatDoesNothingHoldsWhatItsResourcesAre(String type, String physicalId, boolean holds) {
        resource("Box", type, physicalId);

        assertEquals(holds, StackInstances.holds(stack, instance, List.of("fleet")));
    }

    @ParameterizedTest
    @CsvSource({
            "AWS::EC2::Instance, ",
            "AWS::EC2::Instance, i-replaced",
            "AWS::AutoScaling::AutoScalingGroup, ",
            "AWS::AutoScaling::AutoScalingGroup, replaced"
    })
    void anInstanceTheRunningOperationLaunchedIsHeldBeforeItsResourceIsDone(String type, String physicalId) {
        resource("Box", type, physicalId);
        assertFalse(holds());

        StackOperation operation = StackOperation.begin("UPDATE_STACK", START);
        stack.getOperations().add(operation);
        assertTrue(holds());

        operation.end(true, START.plusSeconds(1));
        assertFalse(holds());
    }

    @Test
    void oneFromBeforeTheOperationIsNot() {
        resource("Box", "AWS::EC2::Instance", null);
        stack.getOperations().add(StackOperation.begin("UPDATE_STACK", START.plusMillis(1)));

        assertFalse(holds());
        instance.setLaunchTime(null);
        assertFalse(holds());
    }

    @Test
    void aStartDuringTheOperationMakesNoInstanceItsOwn() {
        resource("Box", "AWS::EC2::Instance", null);
        stack.getOperations().add(StackOperation.begin("UPDATE_STACK", START.plusSeconds(60)));
        InstanceNetworkInterface primary = new InstanceNetworkInterface();
        primary.setAttachTime("2026-01-01T00:00:00.000Z");
        InstanceNetworkInterface later = new InstanceNetworkInterface();
        later.setAttachTime("2026-01-01T00:01:30.000Z");
        instance.setNetworkInterfaces(List.of(later, primary));

        instance.setLaunchTime(START.plusSeconds(120));
        assertFalse(holds());

        primary.setAttachTime("2026-01-01T00:01:10.000Z");
        assertTrue(holds(), "one the operation launched and started again");
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:cloudformation:stack-id", "aws:cloudformation:logical-id"})
    void oneOfAnotherStackOrResourceIsNot(String key) {
        resource("Box", "AWS::EC2::Instance", null);
        resource("Topic", "AWS::SNS::Topic", null);
        stack.getOperations().add(StackOperation.begin("CREATE_STACK", START));
        assertTrue(holds());

        for (String value : List.of("Topic", "one", STACK_ID + "2")) {
            tag(key, value);
            assertFalse(holds(), value);
        }
        instance.getTags().removeIf(tag -> key.equals(tag.getKey()));
        assertFalse(holds());
    }

    @Test
    void aDeletedStackHoldsNone() {
        resource("Box", "AWS::EC2::Instance", "i-1");
        assertTrue(holds());

        stack.setStatus("DELETE_COMPLETE");
        assertFalse(holds());
    }

    private boolean holds() {
        return StackInstances.holds(stack, instance, List.of());
    }

    private void resource(String logicalId, String type, String physicalId) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(type);
        resource.setPhysicalId(physicalId);
        stack.getResources().put(logicalId, resource);
    }

    private void tag(String key, String value) {
        List<Tag> tags = new ArrayList<>(instance.getTags());
        tags.removeIf(tag -> key.equals(tag.getKey()));
        tags.add(new Tag(key, value));
        instance.setTags(tags);
    }
}
