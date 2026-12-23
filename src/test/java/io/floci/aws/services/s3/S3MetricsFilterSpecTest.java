package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which requests a stored bucket metrics configuration counts, read from the form it is stored in. */
class S3MetricsFilterSpecTest {

    private static S3MetricsFilterSpec spec(String stored) {
        return S3MetricsFilterSpec.parse(stored).orElseThrow();
    }

    @Test
    void aConfigurationWithoutAFilterCountsEveryRequestIncludingBucketLevelOnes() {
        S3MetricsFilterSpec spec = spec("<Id>EntireBucket</Id>");

        assertEquals("EntireBucket", spec.id());
        assertTrue(spec.matches(null, Map.of()));
        assertTrue(spec.matches("a/b.txt", Map.of()));
    }

    @Test
    void aPrefixFilterCountsTheObjectsUnderThePrefixOnly() {
        S3MetricsFilterSpec spec = spec("<Id>images</Id><Filter><Prefix>images/</Prefix></Filter>");

        assertTrue(spec.matches("images/a.png", Map.of()));
        assertFalse(spec.matches("docs/a.txt", Map.of()));
        assertFalse(spec.matches(null, Map.of()));
        assertFalse(spec.matches("", Map.of()));
    }

    @Test
    void aTagFilterCountsTheObjectsHoldingTheTag() {
        S3MetricsFilterSpec spec = spec(
                "<Id>blue</Id><Filter><Tag><Key>team</Key><Value>blue</Value></Tag></Filter>");

        assertTrue(spec.needsObjectTags());
        assertTrue(spec.matches("a.txt", Map.of("team", "blue", "other", "x")));
        assertFalse(spec.matches("a.txt", Map.of("team", "red")));
        assertFalse(spec.matches("a.txt", Map.of()));
        assertFalse(spec.matches(null, Map.of("team", "blue")));
    }

    @Test
    void anAndFilterNeedsEveryConjunct() {
        S3MetricsFilterSpec spec = spec("<Id>both</Id><Filter><And><Prefix>logs/</Prefix>"
                + "<Tag><Key>env</Key><Value>prod</Value></Tag><Tag><Key>team</Key><Value>core</Value></Tag>"
                + "</And></Filter>");

        assertTrue(spec.matches("logs/a", Map.of("env", "prod", "team", "core")));
        assertFalse(spec.matches("logs/a", Map.of("env", "prod")));
        assertFalse(spec.matches("other/a", Map.of("env", "prod", "team", "core")));
    }

    @Test
    void anAccessPointFilterCountsNothingBecauseFlociRoutesNoAccessPointRequestsToTheBucket() {
        S3MetricsFilterSpec spec = spec("<Id>ap</Id><Filter><AccessPointArn>"
                + "arn:aws:s3:us-east-1:111111111111:accesspoint/ap</AccessPointArn></Filter>");

        assertFalse(spec.matches("a.txt", Map.of()));
        assertFalse(spec.matches(null, Map.of()));
    }

    @Test
    void aDocumentWithoutAnIdOrNotWellFormedIsNotAConfiguration() {
        assertTrue(S3MetricsFilterSpec.parse("<Filter><Prefix>a</Prefix></Filter>").isEmpty());
        assertTrue(S3MetricsFilterSpec.parse("<Id>broken").isEmpty());
        assertTrue(S3MetricsFilterSpec.parse(null).isEmpty());
    }
}
