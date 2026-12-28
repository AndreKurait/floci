package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.AllocateAddressResponse;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** An {@code AWS::EC2::EIP} that takes over the address another account offers, its {@code TransferAddress}. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAddressTransferIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String SOURCE = "867711110011";
    private static final String REST = allow("ec2:CreateTags", "ec2:ReleaseAddress");

    private Ec2Client source;
    private Ec2Client target;
    private AllocateAddressResponse address;

    @BeforeEach
    void anAddressToOffer() {
        source = AwsTestClients.create(Ec2Client.builder(), SOURCE, Region.US_EAST_1, baseUri);
        target = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        address = source.allocateAddress();
    }

    @AfterEach
    void close() {
        source.describeAddresses().addresses().forEach(held -> source.releaseAddress(request -> request
                .allocationId(held.allocationId())));
        source.close();
        target.close();
    }

    @Test
    void theStackTakesTheAddressOverAndReleasesItInTheEnd() {
        source.enableAddressTransfer(request -> request.allocationId(address.allocationId())
                .transferAccountId(account));
        Map<String, String> caller = caller(STACKS_ONLY, REST, statement("Allow", "ec2:AcceptAddressTransfer",
                "arn:aws:ec2:us-east-1:" + account + ":elastic-ip/" + address.allocationId()));

        deploy("CreateStack", caller, template(), "CREATE_COMPLETE");

        Address taken = target.describeAddresses().addresses().getFirst();
        assertEquals(address.publicIp(), taken.publicIp());
        assertEquals("red", taken.tags().stream().filter(tag -> "team".equals(tag.key())).findFirst().orElseThrow()
                .value());
        assertEquals(List.of(), source.describeAddresses().addresses());
        deleteStack(caller);
        assertEquals(List.of(), target.describeAddresses().addresses());
    }

    @Test
    void whoMayOnlyAllocateAddressesTakesNoneOver() {
        source.enableAddressTransfer(request -> request.allocationId(address.allocationId())
                .transferAccountId(account));

        assertCreateRefused(caller(STACKS_ONLY, REST, allow("ec2:AllocateAddress")), template(),
                "ec2:AcceptAddressTransfer", address.allocationId());

        assertEquals(List.of(), target.describeAddresses().addresses());
        assertEquals("pending", source.describeAddressTransfers(request -> request
                .allocationIds(address.allocationId())).addressTransfers().getFirst()
                .addressTransferStatusAsString());
    }

    @Test
    void anAddressNobodyOffersIsNotTakenOver() {
        createAs(root, template(), null);

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("'" + address.publicIp() + "' does not exist or is not available."));
        assertEquals(List.of(), target.describeAddresses().addresses());
    }

    private String template() {
        return resource("AWS::EC2::EIP", "\"TransferAddress\":\"" + address.publicIp()
                + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]");
    }
}
