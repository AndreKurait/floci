package io.floci.aws.services.ec2;

import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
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

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @Test
    void anAssociationThatIsNotThereIsRefusedAndTheLiveOneStays() {
        Ec2Client ec2 = account.client(Ec2Client.builder());
        String subnet = ec2.describeSubnets().subnets().getFirst().subnetId();
        String networkInterface = ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
        String allocation = ec2.allocateAddress(request -> {}).allocationId();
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
