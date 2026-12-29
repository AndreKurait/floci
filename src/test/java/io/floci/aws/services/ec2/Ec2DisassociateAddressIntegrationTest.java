package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * DisassociateAddress of an association that is not there, as AWS answered it once
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_op_contract_disassociate_address.py">
 * the address was disassociated</a> and for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_disassociate_address_allocation_id_as_association_id_rejected.py">
 * the id of an allocation</a>.
 */
@QuarkusTest
class Ec2DisassociateAddressIntegrationTest {

    private static final String ACCOUNT = "555566668263";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anAssociationThatIsNotThereIsRefusedAndTheLiveOneStays() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        String subnet = ec2.describeSubnets().subnets().getFirst().subnetId();
        String networkInterface = ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(networkInterface)));
        String allocation = ec2.allocateAddress(request -> {}).allocationId();
        cleanup.register(() -> ec2.releaseAddress(request -> request.allocationId(allocation)));
        String association = ec2.associateAddress(request -> request.allocationId(allocation)
                .networkInterfaceId(networkInterface)).associationId();

        for (String id : List.of(allocation, "eipassoc-0123456789abcdef0")) {
            assertNotFound(ec2, id);
        }
        assertAwsError("MissingParameter", 400, () -> ec2.disassociateAddress(request -> {}));
        assertEquals(association, address(ec2, allocation).associationId());
        assertEquals(networkInterface, address(ec2, allocation).networkInterfaceId());

        ec2.disassociateAddress(request -> request.associationId(association));
        assertNull(address(ec2, allocation).associationId());
        assertNotFound(ec2, association);
    }

    private static void assertNotFound(Ec2Client ec2, String association) {
        assertAwsError("InvalidAssociationID.NotFound", 400, "The association ID '" + association + "' does not exist",
                () -> ec2.disassociateAddress(request -> request.associationId(association)));
    }

    private static Address address(Ec2Client ec2, String allocation) {
        return ec2.describeAddresses(request -> request.allocationIds(allocation)).addresses().getFirst();
    }
}
