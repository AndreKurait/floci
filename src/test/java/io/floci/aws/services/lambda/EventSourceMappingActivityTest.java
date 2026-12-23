package io.floci.aws.services.lambda;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EventSourceMappingActivityTest {

    private final EventSourceMappingActivity activity = new EventSourceMappingActivity();

    @Test
    void drainHandsOverTheEventsOfOneMappingAndStartsItsNextTickEmpty() {
        activity.polled("a", 3);
        activity.polled("a", 2);
        activity.filteredOut("a", 1);
        activity.invoked("a", 4);
        activity.failedInvoke("a", 1);
        activity.deleted("a", 3);
        activity.dropped("a", 1);
        activity.onFailureDestinationDelivered("a", 2);
        activity.polled("b", 9);

        assertEquals(new EventSourceMappingActivity.Snapshot(5, 1, 4, 1, 3, 1, 2), activity.drain("a"));
        assertEquals(new EventSourceMappingActivity.Snapshot(0, 0, 0, 0, 0, 0, 0), activity.drain("a"));
        assertEquals(9, activity.drain("b").polled());
    }

    @Test
    void aMappingThatDidNothingDrainsAsZero() {
        assertEquals(new EventSourceMappingActivity.Snapshot(0, 0, 0, 0, 0, 0, 0), activity.drain("unknown"));
    }

    @Test
    void retainOnlyForgetsTheMappingsThatAreGone() {
        activity.polled("kept", 1);
        activity.polled("gone", 1);

        activity.retainOnly(Set.of("kept"));

        assertEquals(1, activity.drain("kept").polled());
        assertEquals(0, activity.drain("gone").polled());
    }
}
