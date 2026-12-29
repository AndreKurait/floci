package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.StackDriftRecord;
import io.floci.aws.services.cloudformation.model.StackDriftRecord.Detection;
import io.floci.aws.services.cloudformation.model.StackDriftRecord.ResourceDrift;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class KnownDriftTest {

    private static final String STACK = "arn:aws:cloudformation:us-east-1:000000000000:stack/drift/1";
    private static final Instant EARLY = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant LATE = Instant.parse("2026-01-02T00:00:00Z");

    @Test
    void aStackNothingCheckedIsNotChecked() {
        assertEquals("NOT_CHECKED", KnownDrift.NONE.stackStatus());
        assertNull(KnownDrift.NONE.lastCheck());
        assertEquals("NOT_CHECKED", KnownDrift.NONE.resourceStatus(resource("First", "topic-1")));
    }

    @ParameterizedTest
    @CsvSource({"IN_SYNC, IN_SYNC, IN_SYNC", "IN_SYNC, MODIFIED, DRIFTED", "DELETED, IN_SYNC, DRIFTED"})
    void aStackHasDriftedWhenOneOfItsResourcesHas(String first, String second, String stack) {
        KnownDrift known = known(Map.of(), drift("First", first, EARLY), drift("Second", second, LATE));

        assertEquals(stack, known.stackStatus());
        assertEquals(LATE, known.lastCheck());
        assertEquals(first, known.resourceStatus(resource("First", "id-First")));
        assertEquals(second, known.resourceStatus(resource("Second", "id-Second")));
        assertEquals("NOT_CHECKED", known.resourceStatus(resource("Third", "id-Third")));
    }

    @Test
    void aResourceReplacedSinceItsCheckIsNotChecked() {
        KnownDrift known = known(Map.of(), drift("First", "IN_SYNC", EARLY));

        assertEquals("NOT_CHECKED", known.resourceStatus(resource("First", "id-of-another")));
    }

    @Test
    void aDetectionThatFoundNoResourceToCheckLeavesTheStackInSync() {
        KnownDrift known = known(Map.of("d", new Detection(STACK, "d", "IN_SYNC", LATE, 0)));

        assertEquals("IN_SYNC", known.stackStatus());
        assertEquals(LATE, known.lastCheck());
    }

    private static KnownDrift known(Map<String, Detection> detections, ResourceDrift... resources) {
        Map<String, ResourceDrift> byId = new HashMap<>();
        List.of(resources).forEach(resource -> byId.put(resource.logicalId(), resource));
        return new KnownDrift(new StackDriftRecord("000000000000", "us-east-1", STACK, 1, byId, detections));
    }

    private static ResourceDrift drift(String logicalId, String status, Instant at) {
        return new ResourceDrift(STACK, logicalId, "id-" + logicalId, "AWS::SNS::Topic", null, null, status, at,
                List.of());
    }

    private static StackResource resource(String logicalId, String physicalId) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setPhysicalId(physicalId);
        return resource;
    }
}
