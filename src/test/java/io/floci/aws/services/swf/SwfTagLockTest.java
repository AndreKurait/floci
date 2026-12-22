package io.floci.aws.services.swf;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.swf.model.SwfDomain;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * A tag write reads the stored domain, changes its tags and stores it, and a failed store gives it its old tags back:
 * it takes the domain's lock, as the domain's executions' writes do, so two tag writes never interleave.
 */
class SwfTagLockTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Test
    void aTagWriteInFlightHoldsTheDomainsLock() throws Exception {
        ParkingStore<SwfDomain> domains = new ParkingStore<>();
        SwfService service = new SwfService(new InMemoryStorageFactory(ACCOUNT).withStore("swf-domains.json", domains),
                new RegionResolver(REGION, ACCOUNT), Clock.systemUTC(), mock(LambdaInvoker.class));
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        service.registerDomain("tagged", "d", "7", tags, REGION);
        String arn = service.domainArnFor(service.describeDomain(REGION, "tagged"), REGION);
        domains.parkNextWrite();

        assertOperationWaitsForParkedStore(domains,
                () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.untagResource(arn, List.of("owner")));

        assertEquals(Map.of("env", "dev"), service.listTagsForResource(arn));
    }
}
