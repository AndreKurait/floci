package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::EC2::EIPAssociation} over the real EC2 service. */
class Ec2EipAssociationCfnProvisionerTest {

    private static final String REGION = "us-east-1";

    private final Ec2Service ec2 = Ec2ServiceFixtures.mockModeService();
    private final Ec2EipAssociationCfnProvisioner provisioner = new Ec2EipAssociationCfnProvisioner(ec2);
    private final String subnet = ec2.createSubnet(REGION, ec2.createVpc(REGION, "10.0.0.0/16", false).getVpcId(),
            "10.0.1.0/24", null).getSubnetId();
    private final String port = ec2.createNetworkInterface(REGION, subnet, null, "10.0.1.20", List.of("10.0.1.21"),
            List.of(), List.of()).getNetworkInterfaceId();
    private final String instance = ec2.runInstances(REGION, "ami-12345678", "t3.micro", 1, 1, null, List.of(), subnet,
            null, List.of(), null, null, null, null, 0).getInstances().getFirst().getInstanceId();
    private final String first = ec2.allocateAddress(REGION).getAllocationId();
    private final String second = ec2.allocateAddress(REGION).getAllocationId();

    /** The second private address is told apart from the first, which is what no PrivateIpAddress means. */
    @Test
    void anAddressMovesFromAnInterfaceToAnInstanceAndARollbackPutsItBack() {
        String onPort = on(first, "NetworkInterfaceId", port).replace("}", ", \"PrivateIpAddress\": \"10.0.1.21\"}");
        StackResource made = ProvisionContexts.provisionCreate(provisioner, "AWS::EC2::EIPAssociation", onPort);
        assertHeld(made, first, null, port, "10.0.1.21");

        StackResource moved = updated(made, onPort, on(first, "InstanceId", instance));
        assertNotEquals(made.getPhysicalId(), moved.getPhysicalId());
        assertEquals(instance, address(first).getInstanceId());

        provisioner.rollbackUpdate(moved);
        assertHeld(moved, first, null, port, "10.0.1.21");

        StackResource again = updated(moved, onPort, on(first, "InstanceId", instance));
        provisioner.completeUpdate(again);
        assertEquals(List.of(again.getPhysicalId(), instance),
                List.of(address(first).getAssociationId(), address(first).getInstanceId()));

        provisioner.delete(again, REGION);
        provisioner.delete(again, REGION);
        assertNull(address(first).getAssociationId());
    }

    /** The instance has one address at a time, so the second ends the association of the first. */
    @Test
    void anotherAddressTakesTheInstanceAndARollbackGivesItBack() {
        String before = on(first, "InstanceId", instance);
        StackResource made = ProvisionContexts.provisionCreate(provisioner, "AWS::EC2::EIPAssociation", before);

        StackResource other = updated(made, before, on(second, "InstanceId", instance));
        assertEquals(Arrays.asList(null, instance), Arrays.asList(address(first).getInstanceId(),
                address(second).getInstanceId()));

        provisioner.rollbackUpdate(other);
        assertEquals(Arrays.asList(instance, null), Arrays.asList(address(first).getInstanceId(),
                address(second).getInstanceId()));
        assertEquals(address(first).getAssociationId(), other.getPhysicalId());
    }

    /** An association that is still there after the update needs no second one. */
    @Test
    void aRollbackLeavesAnAssociationThatTheUpdateDidNotEnd() {
        String before = on(first, "InstanceId", instance);
        StackResource made = ProvisionContexts.provisionCreate(provisioner, "AWS::EC2::EIPAssociation", before);

        StackResource other = updated(made, before, on(second, "NetworkInterfaceId", port));
        provisioner.rollbackUpdate(other);

        assertEquals(made.getPhysicalId(), other.getPhysicalId());
        assertEquals(made.getPhysicalId(), address(first).getAssociationId());
        assertNull(address(second).getAssociationId());
    }

    @Test
    void anAddressIsAlsoNamedByItsPublicIp() {
        String publicIp = address(first).getPublicIp();
        String properties = "{\"EIP\": \"%s\", \"InstanceId\": \"%s\"}".formatted(publicIp, instance);
        StackResource made = ProvisionContexts.provisionCreate(provisioner, "AWS::EC2::EIPAssociation", properties);
        assertEquals(made.getPhysicalId(), address(first).getAssociationId());

        AwsRefusals.assertRefused("InvalidAddress.NotFound", "Address '192.0.2.1' not found.",
                () -> ProvisionContexts.provisionCreate(provisioner, "AWS::EC2::EIPAssociation",
                        properties.replace(publicIp, "192.0.2.1")));
        AwsRefusals.assertRefused("MissingParameter", "The request must contain the parameter AllocationId",
                () -> ProvisionContexts.provisionCreate(provisioner, "AWS::EC2::EIPAssociation",
                        "{\"InstanceId\": \"" + instance + "\"}"));
    }

    @Test
    void aTemplateThatSetsTheReadOnlyIdAssociatesNothing() {
        ProvisionContexts.assertReadOnlyRefused(provisioner, "AWS::EC2::EIPAssociation",
                on(first, "InstanceId", instance), "Id", "\"mine\"");

        assertNull(address(first).getAssociationId());
    }

    private void assertHeld(StackResource resource, String allocation, String instanceId, String interfaceId,
                            String privateIp) {
        Address address = address(allocation);
        assertEquals(Arrays.asList(resource.getPhysicalId(), instanceId, interfaceId, privateIp),
                Arrays.asList(address.getAssociationId(), address.getInstanceId(), address.getNetworkInterfaceId(),
                        address.getPrivateIpAddress()));
        assertEquals(resource.getPhysicalId(), resource.getAttributes().get("Id"));
    }

    private Address address(String allocation) {
        return ec2.describeAddresses(REGION, List.of(allocation), Map.of()).getFirst();
    }

    private static String on(String allocation, String target, String id) {
        return "{\"AllocationId\": \"%s\", \"%s\": \"%s\"}".formatted(allocation, target, id);
    }

    private StackResource updated(StackResource current, String before, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, before, properties);
    }
}
