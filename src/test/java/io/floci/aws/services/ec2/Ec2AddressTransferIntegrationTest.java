package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.AddressTransfer;
import software.amazon.awssdk.services.ec2.model.AllocateAddressResponse;
import software.amazon.awssdk.services.ec2.model.DescribeAddressTransfersResponse;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Elastic IPs handed from one account to another, by the EC2 user guide's
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/transfer-EIPs-intro-ec2.html">Transfer an Elastic IP
 * address between AWS accounts</a>.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class Ec2AddressTransferIntegrationTest {

    private static final String OWNER = "867711110001";
    private static final String RECIPIENT = "867711110002";
    private static final String OTHER = "867711110003";
    private static final String NO_OFFER = "InvalidAddress.NotFound";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    MutableClock clock;

    private Ec2Client owner;
    private Ec2Client recipient;
    private Ec2Client other;

    @BeforeEach
    void setUp() {
        cleanup.register(clock::reset);
        owner = client(OWNER);
        recipient = client(RECIPIENT);
        other = client(OTHER);
    }

    @Test
    void theAccountAnAddressIsOfferedToTakesItOverWithoutItsTags() {
        AllocateAddressResponse address = owner.allocateAddress(request -> request.tagSpecifications(tags ->
                tags.resourceType(ResourceType.ELASTIC_IP).tags(tag -> tag.key("of").value("owner"))));
        AddressTransfer offer = enable(address.allocationId(), RECIPIENT);
        assertEquals("pending", offer.addressTransferStatusAsString());
        assertEquals(address.publicIp(), offer.publicIp());
        assertEquals(RECIPIENT, offer.transferAccountId());
        assertNull(offer.transferOfferAcceptedTimestamp());
        assertEquals(List.of(offer), transfers(owner, address.allocationId()));
        assertEquals(List.of(), recipient.describeAddressTransfers(request -> { }).addressTransfers(),
                "the source account sees its transfers, the transfer account sees the address once it has it");

        assertAwsError(NO_OFFER, 400, () -> accept(other, address.publicIp()));
        AddressTransfer accepted = recipient.acceptAddressTransfer(request -> request.address(address.publicIp())
                .tagSpecifications(tags -> tags.resourceType(ResourceType.ELASTIC_IP)
                        .tags(tag -> tag.key("of").value("recipient")))).addressTransfer();
        release(recipient, accepted.allocationId());
        assertEquals("accepted", accepted.addressTransferStatusAsString());
        assertEquals(address.publicIp(), accepted.publicIp());

        Address taken = recipient.describeAddresses(request -> request.publicIps(address.publicIp())).addresses()
                .getFirst();
        assertEquals(accepted.allocationId(), taken.allocationId());
        assertEquals(List.of(Tag.builder().key("of").value("recipient").build()), taken.tags());
        assertTrue(owner.describeAddresses().addresses().stream()
                .noneMatch(held -> held.publicIp().equals(address.publicIp())));
        assertAwsError(NO_OFFER, 400, () -> accept(recipient, address.publicIp()));

        assertEquals(List.of(accepted), transfers(owner, address.allocationId()));
        clock.advance(Duration.ofDays(14));
        assertAwsError("InvalidAllocationID.NotFound", 400, () -> transfers(owner, address.allocationId()));
    }

    @Test
    void anAddressInUseIsOfferedButNotTakenOver() {
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", OWNER);
        String networkInterface = owner.createNetworkInterface(request -> request.subnetId(subnet))
                .networkInterface().networkInterfaceId();
        cleanup.register(() -> owner.deleteNetworkInterface(request -> request.networkInterfaceId(networkInterface)));
        AllocateAddressResponse address = owner.allocateAddress();
        String association = owner.associateAddress(request -> request.allocationId(address.allocationId())
                .networkInterfaceId(networkInterface)).associationId();
        enable(address.allocationId(), RECIPIENT);

        assertAwsError("InvalidTransfer.AddressAssociated", 400, () -> accept(recipient, address.publicIp()));
        assertEquals(association, owner.describeAddresses(request -> request.allocationIds(address.allocationId()))
                .addresses().getFirst().associationId());

        owner.disassociateAddress(request -> request.associationId(association));
        release(recipient, accept(recipient, address.publicIp()).allocationId());
    }

    @Test
    void anOfferEndsAfterSevenDaysOrWhenItIsTakenBackOrGivenToAnother() {
        AllocateAddressResponse address = owner.allocateAddress();
        release(owner, address.allocationId());
        enable(address.allocationId(), RECIPIENT);
        clock.advance(Duration.ofDays(7));
        assertEquals(List.of(), transfers(owner, address.allocationId()));
        assertAwsError(NO_OFFER, 400, () -> accept(recipient, address.publicIp()));

        enable(address.allocationId(), RECIPIENT);
        assertEquals("disabled", owner.disableAddressTransfer(request -> request
                .allocationId(address.allocationId())).addressTransfer().addressTransferStatusAsString());
        assertAwsError(NO_OFFER, 400, () -> accept(recipient, address.publicIp()));

        enable(address.allocationId(), RECIPIENT);
        enable(address.allocationId(), OTHER);
        assertEquals(List.of(OTHER), transfers(owner, address.allocationId()).stream()
                .map(AddressTransfer::transferAccountId).toList());
        assertAwsError(NO_OFFER, 400, () -> accept(recipient, address.publicIp()));
    }

    @Test
    void anAddressItsOwnerReleasedIsNotOfferedUntilTheOwnerHasItAgain() {
        AllocateAddressResponse address = owner.allocateAddress();
        enable(address.allocationId(), RECIPIENT);
        owner.releaseAddress(request -> request.allocationId(address.allocationId()));
        assertAwsError(NO_OFFER, 400, () -> accept(recipient, address.publicIp()));

        String again = owner.allocateAddress(request -> request.address(address.publicIp())).allocationId();
        enable(again, RECIPIENT);
        AddressTransfer accepted = accept(recipient, address.publicIp());
        release(recipient, accepted.allocationId());
        assertEquals(again, accepted.allocationId());
    }

    @Test
    void anOfferNamesAnAddressOfTheCallerAndAnotherAccount() {
        AllocateAddressResponse address = owner.allocateAddress();
        release(owner, address.allocationId());

        assertAwsError("InvalidParameterValue", 400, () -> enable(address.allocationId(), OWNER));
        assertAwsError("InvalidParameterValue", 400, () -> enable(address.allocationId(), "12345"));
        assertAwsError("InvalidElasticIpID.NotFound", 400, () -> other.enableAddressTransfer(request -> request
                .allocationId(address.allocationId()).transferAccountId(RECIPIENT)));
        assertAwsError("InvalidElasticIpID.NotFound", 400, () -> other.disableAddressTransfer(request -> request
                .allocationId(address.allocationId())));
        assertAwsError("InvalidAddress.Malformed", 400, () -> accept(recipient, "not-an-address"));
        assertAwsError("DryRunOperation", 412, () -> owner.enableAddressTransfer(request -> request.dryRun(true)
                .allocationId(address.allocationId()).transferAccountId(RECIPIENT)));
        assertEquals(List.of(), transfers(owner, address.allocationId()));
    }

    @Test
    void theOffersOfAnAccountAreListedInPages() {
        List<String> offered = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String allocation = other.allocateAddress().allocationId();
            release(other, allocation);
            other.enableAddressTransfer(request -> request.allocationId(allocation).transferAccountId(RECIPIENT));
            offered.add(allocation);
        }

        DescribeAddressTransfersResponse first = other.describeAddressTransfers(request -> request.maxResults(5));
        DescribeAddressTransfersResponse last = other.describeAddressTransfers(request -> request.maxResults(5)
                .nextToken(first.nextToken()));
        List<String> listed = new ArrayList<>(first.addressTransfers().stream()
                .map(AddressTransfer::allocationId).toList());
        assertEquals(5, listed.size());
        listed.addAll(last.addressTransfers().stream().map(AddressTransfer::allocationId).toList());
        assertEquals(offered.stream().sorted().toList(), listed);
        assertNull(last.nextToken());
        assertAwsError("InvalidMaxResults", 400, () -> other.describeAddressTransfers(request -> request
                .maxResults(4)));
    }

    @Test
    void eachSideIsCheckedOnTheAddress() {
        AllocateAddressResponse address = owner.allocateAddress();
        AllocateAddressResponse another = owner.allocateAddress();
        release(owner, another.allocationId());

        try (Ec2Client source = user(OWNER, statement("EnableAddressTransfer", OWNER, address.allocationId()))) {
            assertAwsError("UnauthorizedOperation", 403, () -> source.enableAddressTransfer(request -> request
                    .allocationId(another.allocationId()).transferAccountId(RECIPIENT)));
            source.enableAddressTransfer(request -> request.allocationId(address.allocationId())
                    .transferAccountId(RECIPIENT));
            assertAwsError("UnauthorizedOperation", 403, () -> source.disableAddressTransfer(request -> request
                    .allocationId(address.allocationId())));
            assertAwsError("UnauthorizedOperation", 403, () -> source.describeAddressTransfers(request -> { }));
        }
        enable(another.allocationId(), RECIPIENT);

        try (Ec2Client target = user(RECIPIENT, statement("AcceptAddressTransfer", RECIPIENT,
                address.allocationId()))) {
            assertAwsError("UnauthorizedOperation", 403, () -> accept(target, another.publicIp()));
            assertAwsError("UnauthorizedOperation", 403, () -> target.acceptAddressTransfer(request -> request
                    .address(address.publicIp()).tagSpecifications(tags -> tags
                            .resourceType(ResourceType.ELASTIC_IP).tags(tag -> tag.key("k").value("v")))));
            release(recipient, accept(target, address.publicIp()).allocationId());
        }
    }

    private AddressTransfer enable(String allocationId, String transferAccountId) {
        return owner.enableAddressTransfer(request -> request.allocationId(allocationId)
                .transferAccountId(transferAccountId)).addressTransfer();
    }

    private static AddressTransfer accept(Ec2Client client, String publicIp) {
        return client.acceptAddressTransfer(request -> request.address(publicIp)).addressTransfer();
    }

    private static List<AddressTransfer> transfers(Ec2Client client, String allocationId) {
        return client.describeAddressTransfers(request -> request.allocationIds(allocationId)).addressTransfers();
    }

    private void release(Ec2Client client, String allocationId) {
        cleanup.register(() -> client.releaseAddress(request -> request.allocationId(allocationId)));
    }

    private static String statement(String action, String account, String allocationId) {
        return "{\"Effect\":\"Allow\",\"Action\":\"ec2:" + action + "\",\"Resource\":\"arn:aws:ec2:us-east-1:"
                + account + ":elastic-ip/" + allocationId + "\"}";
    }

    private Ec2Client user(String account, String statement) {
        String name = uniqueName("transfer-");
        String key = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), name, "only", policyOf(statement));
        return AwsTestClients.create(Ec2Client.builder(), key, Region.US_EAST_1);
    }

    private Ec2Client client(String account) {
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }
}
