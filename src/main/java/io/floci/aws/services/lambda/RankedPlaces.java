package io.floci.aws.services.lambda;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;

/**
 * A number of places, as a semaphore has them. A place that becomes free goes to the lowest rank that waits, and among
 * equal ranks to whoever asked first. Nobody who has a place loses it to a lower rank.
 */
final class RankedPlaces {

    private record Request(int rank, long number, CompletableFuture<Void> granted) {}

    private final PriorityQueue<Request> waiting =
            new PriorityQueue<>(Comparator.comparingInt(Request::rank).thenComparingLong(Request::number));
    private int free;
    private long requests;

    RankedPlaces(int places) {
        this.free = places;
    }

    /** Asks for a place. What it returns completes once the caller has one, which it then has to {@link #release}. */
    synchronized CompletableFuture<Void> request(int rank) {
        if (free > 0) {
            free--;
            return CompletableFuture.completedFuture(null);
        }
        Request request = new Request(rank, requests++, new CompletableFuture<>());
        waiting.add(request);
        return request.granted();
    }

    synchronized void release() {
        Request next = waiting.poll();
        if (next == null) {
            free++;
        } else {
            next.granted().complete(null);
        }
    }
}
