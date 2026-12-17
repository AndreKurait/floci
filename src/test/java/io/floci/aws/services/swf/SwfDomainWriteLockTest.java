package io.floci.aws.services.swf;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.swf.model.SwfDomain;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A domain's tag writes take its lock, and so do the writes that register, deprecate and undeprecate it: one that
 * stored the domain without it could store a status or a first record under a tag write in flight, or be undone by it.
 */
class SwfDomainWriteLockTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:swf:us-east-1:" + ACCOUNT + ":/domain/";

    private ParkingStore<SwfDomain> domains;
    private SwfService service;

    @BeforeEach
    void setUp() {
        domains = new ParkingStore<>();
        service = new SwfService(new InMemoryStorageFactory(ACCOUNT).withStore("swf-domains.json", domains),
                new RegionResolver(REGION, ACCOUNT), Clock.systemUTC(), mock(LambdaInvoker.class));
    }

    /** A tag write on a domain being registered finds the domain only once its registration has stored it. */
    @Test
    void aTagWriteWaitsForTheRegistrationOfTheDomainInFlight() throws Exception {
        domains.parkNextWrite();

        assertOperationWaitsForParkedStore(domains,
                () -> service.registerDomain("fresh", "d", "7", Map.of("owner", "platform"), REGION),
                () -> service.tagResource(ARN + "fresh", Map.of("env", "dev")));

        assertEquals(Map.of("owner", "platform", "env", "dev"), service.listTagsForResource(ARN + "fresh"));
    }

    @Test
    void aDeprecationWaitsForATagWriteInFlight() throws Exception {
        service.registerDomain("tagged", "d", "7", Map.of("owner", "platform"), REGION);
        domains.parkNextWrite();

        assertOperationWaitsForParkedStore(domains,
                () -> service.tagResource(ARN + "tagged", Map.of("env", "dev")),
                () -> service.deprecateDomain(REGION, "tagged"));

        assertTrue(service.describeDomain(REGION, "tagged").isDeprecated());
        assertEquals(Map.of("owner", "platform", "env", "dev"), service.listTagsForResource(ARN + "tagged"));
    }

    @Test
    void anUndeprecationWaitsForATagWriteInFlight() throws Exception {
        service.registerDomain("tagged", "d", "7", Map.of("owner", "platform"), REGION);
        service.deprecateDomain(REGION, "tagged");
        domains.parkNextWrite();

        assertOperationWaitsForParkedStore(domains,
                () -> service.tagResource(ARN + "tagged", Map.of("env", "dev")),
                () -> service.undeprecateDomain(REGION, "tagged"));

        assertFalse(service.describeDomain(REGION, "tagged").isDeprecated());
        assertEquals(Map.of("owner", "platform", "env", "dev"), service.listTagsForResource(ARN + "tagged"));
    }
}
