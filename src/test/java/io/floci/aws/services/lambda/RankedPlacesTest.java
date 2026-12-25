package io.floci.aws.services.lambda;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RankedPlacesTest {

    @Test
    void aPlaceThatBecomesFreeGoesToTheLowestRankAndAmongEqualsToTheFirst() {
        RankedPlaces places = new RankedPlaces(1);
        assertTrue(places.request(9).isDone());
        List<CompletableFuture<Void>> waiting = List.of(places.request(2), places.request(1), places.request(2),
                places.request(0));

        for (int next : List.of(3, 1, 0, 2)) {
            assertFalse(waiting.get(next).isDone());
            places.release();
            assertTrue(waiting.get(next).isDone());
        }
    }

    @Test
    void asManyHaveAPlaceAsThereAreAndNobodyLosesIt() {
        RankedPlaces places = new RankedPlaces(2);
        places.request(5);
        places.request(5);
        places.release();
        places.release();

        List<CompletableFuture<Void>> asked = List.of(places.request(7), places.request(7), places.request(0));

        assertEquals(List.of(true, true, false), asked.stream().map(CompletableFuture::isDone).toList());
    }
}
