package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateIpamPoolRequest;
import software.amazon.awssdk.services.ec2.model.Ipam;
import software.amazon.awssdk.services.ec2.model.IpamPool;
import software.amazon.awssdk.services.ec2.model.IpamPoolCidr;
import software.amazon.awssdk.services.ec2.model.IpamResourceTag;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The allocation rules a pool is created with, and a pool that gets its space by netmask length. */
@QuarkusTest
class Ec2IpamPoolRulesIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    private Ec2Client ec2;
    private Ipam ipam;

    @BeforeEach
    void createIpam() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1, endpoint);
        ipam = ec2.createIpam(request -> {}).ipam();
    }

    @AfterEach
    void deleteIpam() {
        ec2.deleteIpam(request -> request.ipamId(ipam.ipamId()).cascade(true));
        ec2.close();
    }

    @Test
    void aPoolIsReadBackWithTheRulesItWasCreatedWith() {
        String id = pool(request -> request.autoImport(true).allocationMinNetmaskLength(20)
                .allocationMaxNetmaskLength(28).allocationDefaultNetmaskLength(24)
                .allocationResourceTags(tag -> tag.key("team").value("red"), tag -> tag.key("env").value("dev")));
        IpamPool pool = ec2.describeIpamPools(request -> request.ipamPoolIds(id)).ipamPools().getFirst();
        assertTrue(pool.autoImport());
        assertEquals(List.of(20, 28, 24), List.of(pool.allocationMinNetmaskLength(),
                pool.allocationMaxNetmaskLength(), pool.allocationDefaultNetmaskLength()));
        assertEquals(List.of("team=red", "env=dev"), resourceTags(pool));

        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(id).cidr("10.0.0.0/16"));
        assertEquals("10.0.0.0/24",
                ec2.allocateIpamPoolCidr(request -> request.ipamPoolId(id)).ipamPoolAllocation().cidr());

        IpamPool modified = ec2.modifyIpamPool(request -> request.ipamPoolId(id)
                .addAllocationResourceTags(tag -> tag.key("team").value("blue"))
                .removeAllocationResourceTags(tag -> tag.key("env").value("dev"))).ipamPool();
        assertEquals(List.of("team=blue"), resourceTags(modified));
    }

    @Test
    void aChildPoolGetsAFreeBlockOfItsSourceByNetmaskLength() {
        String top = pool(request -> {});
        ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(top).cidr("10.0.0.0/8"));
        String child = pool(request -> request.sourceIpamPoolId(top));

        IpamPoolCidr failed = provision(child, 7);
        assertEquals("failed-provision", failed.stateAsString());
        assertEquals("A CIDR with this netmask length is not available in the parent pool.",
                failed.failureReason().message());
        assertNull(failed.cidr());
        assertEquals(7, failed.netmaskLength());

        IpamPoolCidr provisioned = provision(child, 16);
        assertEquals("10.0.0.0/16", provisioned.cidr());
        assertEquals(16, provisioned.netmaskLength());
        assertEquals(List.of(provisioned), ec2.getIpamPoolCidrs(request -> request.ipamPoolId(child)
                .filters(filter -> filter.name("ipam-pool-cidr-id").values(provisioned.ipamPoolCidrId())))
                .ipamPoolCidrs());
    }

    private String pool(Consumer<CreateIpamPoolRequest.Builder> settings) {
        return ec2.createIpamPool(request -> settings.accept(
                request.ipamScopeId(ipam.privateDefaultScopeId()).addressFamily("ipv4"))).ipamPool().ipamPoolId();
    }

    private IpamPoolCidr provision(String pool, int netmaskLength) {
        return ec2.provisionIpamPoolCidr(request -> request.ipamPoolId(pool).netmaskLength(netmaskLength))
                .ipamPoolCidr();
    }

    private static List<String> resourceTags(IpamPool pool) {
        return pool.allocationResourceTags().stream().map(Ec2IpamPoolRulesIntegrationTest::text).toList();
    }

    private static String text(IpamResourceTag tag) {
        return tag.key() + "=" + tag.value();
    }
}
