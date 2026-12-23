package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.InstanceAttributeName;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2DisableApiTerminationIntegrationTest {

    @Test
    void modifyInstanceAttributeStoresTheTerminationProtection() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String instanceId = launch(ec2);
            assertFalse(protectedAgainstTermination(ec2, instanceId));

            ec2.modifyInstanceAttribute(r -> r.instanceId(instanceId).disableApiTermination(v -> v.value(true)));
            assertTrue(protectedAgainstTermination(ec2, instanceId));

            ec2.modifyInstanceAttribute(r -> r.instanceId(instanceId).disableApiTermination(v -> v.value(false)));
            assertFalse(protectedAgainstTermination(ec2, instanceId));
        }
    }

    @Test
    void terminateInstancesRefusesAProtectedInstanceAndEndsNoneOfTheRequest() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String open = launch(ec2);
            String guarded = launch(ec2);
            ec2.modifyInstanceAttribute(r -> r.instanceId(guarded).disableApiTermination(v -> v.value(true)));

            Ec2Exception refused = assertThrows(Ec2Exception.class,
                    () -> ec2.terminateInstances(r -> r.instanceIds(open, guarded)));

            assertEquals("OperationNotPermitted", refused.awsErrorDetails().errorCode());
            assertTrue(refused.awsErrorDetails().errorMessage().contains(guarded),
                    refused.awsErrorDetails().errorMessage());
            assertFalse(ending(state(ec2, open)), state(ec2, open));
            assertFalse(ending(state(ec2, guarded)), state(ec2, guarded));

            ec2.modifyInstanceAttribute(r -> r.instanceId(guarded).disableApiTermination(v -> v.value(false)));
            ec2.terminateInstances(r -> r.instanceIds(open, guarded));

            assertTrue(ending(state(ec2, guarded)), state(ec2, guarded));
        }
    }

    private static boolean ending(String state) {
        return Set.of("shutting-down", "terminated").contains(state);
    }

    private static String launch(Ec2Client ec2) {
        return ec2.runInstances(r -> r.imageId("ami-alpine").instanceType("t3.micro").minCount(1).maxCount(1))
                .instances().getFirst().instanceId();
    }

    private static boolean protectedAgainstTermination(Ec2Client ec2, String instanceId) {
        return ec2.describeInstanceAttribute(r -> r.instanceId(instanceId)
                .attribute(InstanceAttributeName.DISABLE_API_TERMINATION)).disableApiTermination().value();
    }

    private static String state(Ec2Client ec2, String instanceId) {
        return ec2.describeInstances(r -> r.instanceIds(instanceId))
                .reservations().getFirst().instances().getFirst().state().nameAsString();
    }
}
