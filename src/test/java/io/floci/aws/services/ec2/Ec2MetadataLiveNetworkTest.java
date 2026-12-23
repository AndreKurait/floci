package io.floci.aws.services.ec2;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataLiveNetworkTest {
    private static final String MAC = "02:42:ac:11:00:02";
    private static final String NETWORK = "/meta-data/network/interfaces/macs/" + MAC + "/";

    @Test
    void liveChangesReachCurrentAndHistoricalVersionsWithoutServingDetachedInterfaces() throws Exception {
        AtomicReference<Map<String, Map<String, String>>> interfaces = new AtomicReference<>(
                Map.of(MAC, Map.of("local-ipv4s", "10.0.0.10", "subnet-ipv4-cidr-block", "10.0.0.0/24")));
        try (Ec2MetadataTestFixture fixture = fixture(interfaces)) {
            assertEquals(MAC + "/", fixture.get("/latest/meta-data/network/interfaces/macs/", null).body());
            assertEquals("10.0.0.10", fixture.get("/latest" + NETWORK + "local-ipv4s", null).body());
            interfaces.set(Map.of(MAC, Map.of("local-ipv4s", "10.0.0.20",
                    "subnet-ipv4-cidr-block", "10.0.0.0/24")));
            assertEquals("10.0.0.20", fixture.get("/2014-02-25" + NETWORK + "local-ipv4s", null).body());
            assertEquals("10.0.0.0/24",
                    fixture.get("/2014-02-25" + NETWORK + "subnet-ipv4-cidr-block", null).body());
            interfaces.set(Map.of());
            assertEquals(404, fixture.get("/latest" + NETWORK + "local-ipv4s", null).statusCode());
            assertEquals(404, fixture.get("/2014-02-25" + NETWORK + "local-ipv4s", null).statusCode());
        }
    }

    @Test
    void historicalDirectoriesAndReadsKeepTheirIpv6ReleaseBoundary() throws Exception {
        AtomicReference<Map<String, Map<String, String>>> interfaces = new AtomicReference<>(
                Map.of(MAC, Map.of("local-ipv4s", "10.0.0.10", "ipv6s", "2001:db8::10",
                        "subnet-ipv6-cidr-blocks", "2001:db8::/64")));
        try (Ec2MetadataTestFixture fixture = fixture(interfaces)) {
            String historical = fixture.get("/2014-02-25" + NETWORK, null).body();
            assertTrue(historical.contains("local-ipv4s"));
            assertFalse(historical.contains("ipv6"));
            assertEquals(404, fixture.get("/2014-02-25" + NETWORK + "ipv6s", null).statusCode());
            assertTrue(fixture.get("/latest" + NETWORK, null).body().contains("ipv6s"));
            assertEquals("2001:db8::10", fixture.get("/latest" + NETWORK + "ipv6s", null).body());
        }
    }

    private static Ec2MetadataTestFixture fixture(
            AtomicReference<Map<String, Map<String, String>>> interfaces) throws Exception {
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.networkMetadata(any())).thenAnswer(ignored -> interfaces.get());
        Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture().withEc2(ec2);
        fixture.start(mock(IamService.class));
        return fixture;
    }
}
