package io.floci.aws.services.lambda.runtime;

import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The addresses one execution environment's runtime connects to its Runtime API server from, and the only ones the
 * server admits: the Runtime API hands out the environment's invocations, payloads included, and takes its results,
 * an authorizer's included, so no other container may poll or answer it. A runtime client sends no credential, so
 * where a connection comes from is what tells.
 *
 * <p>The launcher pins them once the environment runs: the container's addresses on its networks, or its helper
 * namespace's, the pod's address, or loopback for a process on this host. A connection that arrives first waits for
 * the pin, then goes on or is closed. It waits paused, holding no thread and none of the slots the listeners' reads of
 * Docker share, and only a few connections may wait on one server, its runtime's and its extensions': any further one
 * is refused. The wait ends with the pin, when the server stops, or {@link #PIN_WAIT_SECONDS} after the first of them
 * arrived: the environment's network is prepared before it runs, which on a busy host takes longer than that. When the
 * addresses cannot be read the launcher pins loopback alone, so the environment fails rather than being served to
 * anyone.
 */
public final class RuntimeApiPeers implements ConnectionAdmission {

    private static final Logger LOG = Logger.getLogger(RuntimeApiPeers.class);

    /** How long a connection that arrives before the pin waits for it, at most: stopping the server ends it sooner. */
    static final long PIN_WAIT_SECONDS = 30;
    /** The most extensions a Lambda function may have, as AWS documents its quotas. */
    static final int MAX_EXTENSIONS = 10;
    /**
     * How many connections may wait for one server's pin: its runtime's {@code /next} and one for each extension, its
     * register and then its event poll, all of which can arrive before the pin on a slow start, with room to spare.
     * The bound is per server, so no environment's wait can take another's or any other listener's.
     */
    static final int MAX_WAITING = 1 + MAX_EXTENSIONS + 5;
    /** The loopback addresses, for a runtime that runs on this host. */
    public static final List<String> LOOPBACK = List.of("127.0.0.1", "::1");

    /** Completes when the pin lands or the wait ends without one: at the deadline, or when the server stops. */
    private final CompletableFuture<Boolean> settled = new CompletableFuture<>();
    private final long waitSeconds;
    private final AtomicBoolean waitStarted = new AtomicBoolean();
    private final AtomicInteger waiting = new AtomicInteger();
    /** The admitted peers; null until pinned. */
    private volatile Set<InetAddress> peers;
    /** The refused peers already reported, so a runtime that keeps retrying is named once. */
    private final Set<InetAddress> refusalReported = ConcurrentHashMap.newKeySet();

    public RuntimeApiPeers() {
        this(PIN_WAIT_SECONDS);
    }

    RuntimeApiPeers(long waitSeconds) {
        this.waitSeconds = waitSeconds;
    }

    /**
     * Admits only connections from {@code addresses}, IP literals; anything else in it is left out. Only the first
     * pin counts: an environment's addresses do not change while it runs.
     */
    public void pin(Collection<String> addresses) {
        Set<InetAddress> literals = new LinkedHashSet<>();
        for (String address : addresses) {
            String literal = address == null ? "" : NetworkExposureGuard.unbracket(address.strip());
            if (!NetworkExposureGuard.isIpLiteral(literal) || NetworkExposureGuard.isWildcard(literal)) {
                continue;
            }
            try {
                literals.add(InetAddress.getByName(literal));
            } catch (UnknownHostException e) {
                LOG.debugv("Not an IP literal: {0}", literal);
            }
        }
        synchronized (this) {
            if (peers != null) {
                return;
            }
            peers = Set.copyOf(literals);
        }
        if (literals.equals(new LinkedHashSet<>(toAddresses(LOOPBACK)))) {
            LOG.warnv("A Lambda Runtime API server admits loopback alone: its environment's addresses were not read, "
                    + "so a runtime connecting from a container address is refused");
        }
        settled.complete(true);
    }

    /** Ends the wait of every connection still waiting for the pin: the server stops, so none will come. */
    public void close() {
        settled.complete(false);
    }

    /** Admits only connections from this host's loopback: a runtime on this host, or addresses that could not be read. */
    public void pinLoopbackOnly() {
        pin(LOOPBACK);
    }

    /** Whether the peers are pinned. */
    public boolean isPinned() {
        return peers != null;
    }

    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        Set<InetAddress> current = peers;
        if (current == null) {
            // Unpinned: wait for the pin, unless the wait is over without one.
            if (settled.isDone()) {
                reportRefusal(peer, null);
                return Verdict.REFUSE;
            }
            return Verdict.AWAIT;
        }
        if (current.contains(peer)) {
            return Verdict.ADMIT;
        }
        reportRefusal(peer, current);
        return Verdict.REFUSE;
    }

    /**
     * Names the first connection refused from {@code peer}, as a runtime refused here fails its environment with only
     * an end of stream to show for it. {@code pinned} is null when the wait for the pin ended without one.
     */
    private void reportRefusal(InetAddress peer, Set<InetAddress> pinned) {
        if (!refusalReported.add(peer)) {
            return;
        }
        if (pinned == null) {
            LOG.warnv("Refused a Lambda Runtime API connection from {0}: its environment''s addresses were never pinned",
                    peer.getHostAddress());
        } else {
            LOG.warnv("Refused a Lambda Runtime API connection from {0}: the environment''s runtime is pinned to {1}",
                    peer.getHostAddress(), pinned.stream().map(InetAddress::getHostAddress).sorted().toList());
        }
    }

    private static Set<InetAddress> toAddresses(List<String> literals) {
        Set<InetAddress> addresses = new LinkedHashSet<>();
        for (String literal : literals) {
            try {
                addresses.add(InetAddress.getByName(literal));
            } catch (UnknownHostException e) {
                LOG.debugv("Not an IP literal: {0}", literal);
            }
        }
        return addresses;
    }

    /** Never blocks: before the pin nothing is admitted here, {@link #awaitVerdict} waits for it instead. */
    @Override
    public boolean admits(InetAddress local, InetAddress peer) {
        Set<InetAddress> current = peers;
        return current != null && current.contains(peer);
    }

    @Override
    public CompletionStage<Boolean> awaitVerdict(InetAddress local, InetAddress peer) {
        if (waiting.incrementAndGet() > MAX_WAITING) {
            waiting.decrementAndGet();
            LOG.debugv("Refused a Runtime API connection from {0}: {1} already wait for its environment''s addresses",
                    peer.getHostAddress(), String.valueOf(MAX_WAITING));
            return CompletableFuture.completedFuture(false);
        }
        if (waitStarted.compareAndSet(false, true)) {
            settled.completeOnTimeout(false, waitSeconds, TimeUnit.SECONDS);
        }
        // Asked again once settled: admitted or refused by the pin, or refused when the wait ended without one.
        return settled.handle((pinnedInTime, failure) -> {
            waiting.decrementAndGet();
            return true;
        });
    }

    /** How many connections wait for the pin now; for tests. */
    int waitingConnections() {
        return waiting.get();
    }
}
