package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A Region label a body or an ARN names is refused when no partition publishes it or admits it by its pattern. */
class RegionResolverRefusesRegionTest {

    private final RegionResolver resolver = new RegionResolver("us-east-1", "000000000000");

    @Test
    void aLabelNoPartitionPlacesIsRefused() {
        assertTrue(resolver.refusesRegion("local-1"));
        assertTrue(resolver.refusesRegion("foo"));
        assertTrue(resolver.refusesRegion(""));
    }

    @Test
    void aPublishedRegionAndOneAPartitionAdmitsByPatternAreNot() {
        assertFalse(resolver.refusesRegion("us-east-1"));
        assertFalse(resolver.refusesRegion("cn-north-1"));
        assertFalse(resolver.refusesRegion("us-gov-west-1"));
        assertFalse(resolver.refusesRegion("eu-fake-9"));
    }
}
