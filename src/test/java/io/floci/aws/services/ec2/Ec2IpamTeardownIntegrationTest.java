package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPoolAllocation;
import software.amazon.awssdk.services.ec2.model.IpamPoolCidr;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** An IPAM taken apart through the Java SDK: from the inside out, and at once with {@code Cascade}. */
@QuarkusTest
class Ec2IpamTeardownIntegrationTest {

    private static final String BLOCK = "10.0.0.0/16";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void anIpamIsDeletedOnceItIsEmpty() {
        try (Ec2Client ec2 = client()) {
            Ipam ipam = ec2.createIpam(request -> {}).ipam();
            String pool = pool(ec2, ipam);
            IpamPoolAllocation allocation = ec2.allocateIpamPoolCidr(request -> request.ipamPoolId(pool)
                    .netmaskLength(24)).ipamPoolAllocation();

            assertAwsError("DependencyViolation", 400, () -> ec2.deleteIpam(request -> request.ipamId(ipam.ipamId())));
            assertAwsError("DependencyViolation", 400, () -> ec2.deleteIpamPool(request -> request.ipamPoolId(pool)));
            assertEquals("failed-deprovision", deprovision(ec2, pool).stateAsString());
            IpamPoolCidr kept = cidr(ec2, pool);
            assertEquals("failed-deprovision", kept.stateAsString());
            assertNotNull(kept.failureReason().message());

            ec2.releaseIpamPoolAllocation(request -> request.ipamPoolId(pool).cidr(allocation.cidr())
                    .ipamPoolAllocationId(allocation.ipamPoolAllocationId()));
            assertEquals("deprovisioned", deprovision(ec2, pool).stateAsString());
            assertEquals("deprovisioned", cidr(ec2, pool).stateAsString());
            assertEquals(List.of(), ec2.getIpamPoolCidrs(request -> request.ipamPoolId(pool)
                    .filters(filter -> filter.name("state").values("provisioned"))).ipamPoolCidrs());
            ec2.deleteIpamPool(request -> request.ipamPoolId(pool));
            ec2.deleteIpam(request -> request.ipamId(ipam.ipamId()));

            assertGone(ec2, ipam, pool);
        }
    }

    @Test
    void cascadeDeletesAnIpamWithItsPools() {
        try (Ec2Client ec2 = client()) {
            Ipam ipam = ec2.createIpam(request -> {}).ipam();
            String first = pool(ec2, ipam);
            ec2.deleteIpamPool(request -> request.ipamPoolId(first).cascade(true));
            String second = pool(ec2, ipam);
            ec2.deleteIpam(request -> request.ipamId(ipam.ipamId()).cascade(true));

            assertGone(ec2, ipam, first, second);
        }
    }

    private Ec2Client client() {
        return AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1, endpoint);
    }

    /** A pool in the private scope with {@link #BLOCK} to give. */
    private static String pool(Ec2Client ec2, Ipam ipam) {
        String pool = ec2.createIpamPool(request -> request.ipamScopeId(ipam.privateDefaultScopeId())
                .addressFamily("ipv4")).ipamPool().ipamPoolId();
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool).cidr(BLOCK));
        return pool;
    }

    private static IpamPoolCidr deprovision(Ec2Client ec2, String pool) {
        return ec2.deprovisionIpamPoolCidr(request -> request.ipamPoolId(pool).cidr(BLOCK)).ipamPoolCidr();
    }

    private static IpamPoolCidr cidr(Ec2Client ec2, String pool) {
        List<IpamPoolCidr> cidrs = ec2.getIpamPoolCidrs(request -> request.ipamPoolId(pool)).ipamPoolCidrs();
        assertEquals(List.of(BLOCK), cidrs.stream().map(IpamPoolCidr::cidr).toList());
        return cidrs.getFirst();
    }

    private static void assertGone(Ec2Client ec2, Ipam ipam, String... pools) {
        for (String pool : pools) {
            assertAwsError("InvalidIpamPoolId.NotFound", 400,
                    () -> ec2.getIpamPoolCidrs(request -> request.ipamPoolId(pool)));
        }
        assertAwsError("InvalidIpamId.NotFound", 400,
                () -> ec2.modifyIpam(request -> request.ipamId(ipam.ipamId()).description("gone")));
    }
}
