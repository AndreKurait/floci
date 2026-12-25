package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AddressFamily;
import software.amazon.awssdk.services.ec2.model.AllocateAddressRequest;
import software.amazon.awssdk.services.ec2.model.AllocateAddressResponse;
import software.amazon.awssdk.services.ec2.model.CreateIpamPoolRequest;
import software.amazon.awssdk.services.ec2.model.DomainType;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPoolAllocation;
import software.amazon.awssdk.services.ec2.model.ResourceType;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Elastic IP addresses that a request names, and those of an IPAM pool. */
@QuarkusTest
class Ec2IpamElasticIpIntegrationTest {

    private static final String ACCOUNT = "555566668190";
    private static final String OWN_RANGE = "130.137.245.0/24";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private Ipam ipam;

    @BeforeEach
    void anIpam() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        ipam = ec2.createIpam(request -> request.operatingRegions(region -> region.regionName("us-east-1"))).ipam();
        cleanup.register(() -> ec2.deleteIpam(request -> request.ipamId(ipam.ipamId()).cascade(true)));
    }

    @Test
    void theAddressesOfAnAmazonPoolFollowOneAnother() {
        String pool = amazonPool();
        for (int length : List.of(27, 31)) {
            assertAwsError("InvalidParameterValue", 400, () -> ec2.provisionIpamPoolCidr(request -> request
                    .ipamPoolId(pool).netmaskLength(length)));
        }
        String block = ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool).netmaskLength(30))
                .ipamPoolCidr().cidr();
        List<String> all = addressesOf(block);
        assertEquals(4, all.size());

        AllocateAddressResponse first = allocate(request -> request.ipamPoolId(pool));
        assertEquals(all.getFirst(), first.publicIp());
        assertEquals(pool, first.publicIpv4Pool());
        assertEquals("us-east-1", first.networkBorderGroup());
        assertEquals(DomainType.VPC, first.domain());
        assertEquals(pool, ec2.describeAddresses(request -> request.allocationIds(first.allocationId())).addresses()
                .getFirst().publicIpv4Pool());
        assertEquals(all.get(2), allocate(request -> request.ipamPoolId(pool).address(all.get(2))).publicIp());
        assertAwsError("InvalidParameterValue", 400, () -> ec2.allocateAddress(request -> request.ipamPoolId(pool)
                .address(all.get(2))));
        assertEquals(all.get(1), allocate(request -> request.ipamPoolId(pool)).publicIp());
        assertEquals(all.get(3), allocate(request -> request.ipamPoolId(pool)).publicIp());
        assertAwsError("InsufficientCidrBlocks", 400, () -> ec2.allocateAddress(request -> request.ipamPoolId(pool)));

        IpamPoolAllocation allocation = allocations(pool).getFirst();
        assertEquals(all.getFirst() + "/32", allocation.cidr());
        assertEquals("eip", allocation.resourceTypeAsString());
        assertEquals(first.allocationId(), allocation.resourceId());
        assertEquals("us-east-1", allocation.resourceRegion());
        assertEquals(ACCOUNT, allocation.resourceOwner());
        assertAwsError("InvalidParameterValue", 400, () -> ec2.releaseIpamPoolAllocation(request -> request
                .ipamPoolId(pool).cidr(allocation.cidr()).ipamPoolAllocationId(allocation.ipamPoolAllocationId())));
        assertAwsError("DependencyViolation", 400, () -> ec2.deprovisionIpamPoolCidr(request -> request
                .ipamPoolId(pool).cidr(block)));

        ec2.releaseAddress(request -> request.allocationId(first.allocationId()));
        assertEquals(3, allocations(pool).size());
        assertEquals(all.getFirst(), allocate(request -> request.ipamPoolId(pool)).publicIp());
    }

    @Test
    void onlyThePoolGivesTheAddressesOfAnAmazonBlock() {
        String pool = amazonPool();
        String block = ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool).netmaskLength(28))
                .ipamPoolCidr().cidr();
        Set<String> given = IntStream.range(0, 254).mapToObj(i -> {
            AllocateAddressResponse made = ec2.allocateAddress();
            ec2.releaseAddress(request -> request.allocationId(made.allocationId()));
            return made.publicIp();
        }).collect(Collectors.toSet());
        addressesOf(block).forEach(address -> assertFalse(given.contains(address), address));
        String own = pool(OWN_RANGE, request -> { });
        try (Ec2Client other = AwsTestClients.create(Ec2Client.builder(), "555566668193", Region.US_EAST_1, endpoint)) {
            for (String address : List.of(addressesOf(block).get(5), "130.137.245.7")) {
                for (Ec2Client client : List.of(ec2, other)) {
                    assertAwsError("InvalidAddress.NotFound", 400, () -> client.allocateAddress(request -> request
                            .address(address)));
                }
            }
        }
        assertEquals(List.of(), allocations(pool));
        assertEquals("130.137.245.7", allocate(request -> request.ipamPoolId(own).address("130.137.245.7")).publicIp());

        ec2.deprovisionIpamPoolCidr(request -> request.ipamPoolId(pool).cidr(block));
        String address = addressesOf(block).get(5);
        assertEquals(address, allocate(request -> request.address(address)).publicIp());
    }

    @Test
    void aPoolGivesNoAddressToARequestItIsNotFor() {
        String pool = pool(OWN_RANGE, request -> request.allocationResourceTags(tag -> tag.key("env").value("prod")));
        String privatePool = pool("10.60.0.0/16", request -> request.ipamScopeId(ipam.privateDefaultScopeId()));
        String unusable = pool("10.61.0.0/16", request -> { });
        String ipv6 = pool("2001:db8::/40", request -> request.addressFamily(AddressFamily.IPV6));
        Consumer<AllocateAddressRequest.Builder> tagged = request -> request.tagSpecifications(tags -> tags
                .resourceType(ResourceType.ELASTIC_IP).tags(tag -> tag.key("env").value("prod")));

        for (Consumer<AllocateAddressRequest.Builder> refused : List.<Consumer<AllocateAddressRequest.Builder>>of(
                request -> request.ipamPoolId(pool), request -> request.ipamPoolId(privatePool),
                request -> request.ipamPoolId(unusable), request -> request.ipamPoolId(ipv6),
                tagged.andThen(request -> request.ipamPoolId(pool).address("130.137.246.1")))) {
            assertAwsError("InvalidParameterValue", 400, () -> ec2.allocateAddress(refused));
        }
        assertAwsError("InvalidParameterCombination", 400, () -> ec2.allocateAddress(tagged.andThen(request -> request
                .ipamPoolId(pool).publicIpv4Pool("ipv4pool-ec2-0123456789abcdef0"))));
        assertAwsError("InvalidAddress.Malformed", 400, () -> ec2.allocateAddress(tagged.andThen(request -> request
                .ipamPoolId(pool).address("130.137.245"))));
        assertAwsError("DryRunOperation", 412, () -> ec2.allocateAddress(tagged.andThen(request -> request
                .ipamPoolId(pool).dryRun(true))));
        try (Ec2Client west = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_WEST_2, endpoint)) {
            assertAwsError("InvalidParameterValue", 400, () -> west.allocateAddress(tagged.andThen(request -> request
                    .ipamPoolId(pool))));
        }
        assertEquals(List.of(), allocations(pool));
        assertEquals("130.137.245.0", allocate(tagged.andThen(request -> request.ipamPoolId(pool))).publicIp());
    }

    @Test
    void aReleasedAddressIsRecoveredWhileNothingHasIt() {
        AllocateAddressResponse lost = ec2.allocateAddress();
        assertAwsError("InvalidAddress.NotFound", 400, () -> ec2.allocateAddress(request -> request
                .address(lost.publicIp())));
        ec2.releaseAddress(request -> request.allocationId(lost.allocationId()));
        AllocateAddressResponse recovered = allocate(request -> request.address(lost.publicIp())
                .domain(DomainType.VPC));
        assertEquals(lost.publicIp(), recovered.publicIp());
        assertEquals("amazon", recovered.publicIpv4Pool());
    }

    @ParameterizedTest
    @CsvSource({"10.0.0.1, InvalidAddress.NotFound", "169.254.169.254, InvalidAddress.NotFound",
            "127.0.0.1, InvalidAddress.NotFound", "203.0.113, InvalidAddress.Malformed",
            "2001:db8::1, InvalidAddress.Malformed"})
    void whatIsNoPublicAddressIsNotRecovered(String address, String code) {
        assertAwsError(code, 400, () -> ec2.allocateAddress(request -> request.address(address)));
    }

    private String amazonPool() {
        return ec2.createIpamPool(request -> request.ipamScopeId(ipam.publicDefaultScopeId())
                .addressFamily(AddressFamily.IPV4).locale("us-east-1").publicIpSource("amazon").awsService("ec2"))
                .ipamPool().ipamPoolId();
    }

    private String pool(String cidr, Consumer<CreateIpamPoolRequest.Builder> settings) {
        String pool = ec2.createIpamPool(request -> settings.accept(request.ipamScopeId(ipam.publicDefaultScopeId())
                .addressFamily(AddressFamily.IPV4).locale("us-east-1").awsService("ec2"))).ipamPool().ipamPoolId();
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool).cidr(cidr));
        return pool;
    }

    private AllocateAddressResponse allocate(Consumer<AllocateAddressRequest.Builder> wanted) {
        AllocateAddressResponse made = ec2.allocateAddress(wanted);
        cleanup.register(() -> {
            if (ec2.describeAddresses().addresses().stream()
                    .anyMatch(held -> made.allocationId().equals(held.allocationId()))) {
                ec2.releaseAddress(request -> request.allocationId(made.allocationId()));
            }
        });
        return made;
    }

    private List<IpamPoolAllocation> allocations(String pool) {
        return ec2.getIpamPoolAllocations(request -> request.ipamPoolId(pool)).ipamPoolAllocations();
    }

    private static List<String> addressesOf(String block) {
        String[] parts = block.split("/");
        int host = parts[0].lastIndexOf('.') + 1;
        int first = Integer.parseInt(parts[0].substring(host));
        return IntStream.range(first, first + (1 << 32 - Integer.parseInt(parts[1])))
                .mapToObj(last -> parts[0].substring(0, host) + last).toList();
    }
}
