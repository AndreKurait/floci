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
        assertTrue(spec.matches(null, Map.of(), null));
        assertTrue(spec.matches("a/b.txt", Map.of(), null));
    }

    @Test
    void aPrefixFilterCountsTheObjectsUnderThePrefixOnly() {
        S3MetricsFilterSpec spec = spec("<Id>images</Id><Filter><Prefix>images/</Prefix></Filter>");

        assertTrue(spec.matches("images/a.png", Map.of(), null));
        assertFalse(spec.matches("docs/a.txt", Map.of(), null));
        assertFalse(spec.matches(null, Map.of(), null));
        assertFalse(spec.matches("", Map.of(), null));
    }

    @Test
    void aTagFilterCountsTheObjectsHoldingTheTag() {
        S3MetricsFilterSpec spec = spec(
                "<Id>blue</Id><Filter><Tag><Key>team</Key><Value>blue</Value></Tag></Filter>");

        assertTrue(spec.needsObjectTags());
        assertTrue(spec.matches("a.txt", Map.of("team", "blue", "other", "x"), null));
        assertFalse(spec.matches("a.txt", Map.of("team", "red"), null));
        assertFalse(spec.matches("a.txt", Map.of(), null));
        assertFalse(spec.matches(null, Map.of("team", "blue"), null));
    }

    @Test
    void anAndFilterNeedsEveryConjunct() {
        S3MetricsFilterSpec spec = spec("<Id>both</Id><Filter><And><Prefix>logs/</Prefix>"
                + "<Tag><Key>env</Key><Value>prod</Value></Tag><Tag><Key>team</Key><Value>core</Value></Tag>"
                + "</And></Filter>");

        assertTrue(spec.matches("logs/a", Map.of("env", "prod", "team", "core"), null));
        assertFalse(spec.matches("logs/a", Map.of("env", "prod"), null));
        assertFalse(spec.matches("other/a", Map.of("env", "prod", "team", "core"), null));
    }

    @Test
    void anAccessPointFilterCountsTheObjectRequestsMadeThroughItAlone() {
        String accessPoint = "arn:aws:s3:us-east-1:111111111111:accesspoint/ap";
        S3MetricsFilterSpec spec = spec("<Id>ap</Id><Filter><AccessPointArn>" + accessPoint
                + "</AccessPointArn></Filter>");

        assertTrue(spec.matches("a.txt", Map.of(), accessPoint));
        assertFalse(spec.matches("a.txt", Map.of(), null));
        assertFalse(spec.matches("a.txt", Map.of(), accessPoint + "2"));
        assertFalse(spec.matches(null, Map.of(), accessPoint));
    }

    @Test
    void anAccessPointAndAPrefixAreBothNeeded() {
        String accessPoint = "arn:aws:s3:us-east-1:111111111111:accesspoint/ap";
        S3MetricsFilterSpec spec = spec("<Id>both</Id><Filter><And><Prefix>logs/</Prefix><AccessPointArn>"
                + accessPoint + "</AccessPointArn></And></Filter>");

        assertTrue(spec.matches("logs/a", Map.of(), accessPoint));
        assertFalse(spec.matches("logs/a", Map.of(), null));
        assertFalse(spec.matches("docs/a", Map.of(), accessPoint));
    }

    @Test
    void aDocumentWithoutAnIdOrNotWellFormedIsNotAConfiguration() {
        assertTrue(S3MetricsFilterSpec.parse("<Filter><Prefix>a</Prefix></Filter>").isEmpty());
        assertTrue(S3MetricsFilterSpec.parse("<Id>broken").isEmpty());
        assertTrue(S3MetricsFilterSpec.parse(null).isEmpty());
    }
}
