package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.DomainNames;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * What a resolver still answers for a name that is gone. "The Route 53 VPC Resolver caches queries that originate in
 * your VPCs, and responds from the cache whenever possible to speed up responses" (Route 53 Developer Guide, "Resolver
 * query logging"), for as long as the TTL allows. The clients of a VPC share what it was asked, and so do the clients
 * in no VPC, whose resolver Floci is as well.
 *
 * <p>Floci reads its records for every query all the same, so a new or changed record answers at once. Only a name that
 * they no longer hold is answered from here, until the TTL of the last answer that they gave has passed.
 */
final class ResolverCache {

    /** The names it keeps at most. The one that was asked first makes room, and its deletion then shows at once. */
    private static final int MAX_NAMES = 10_000;

    /** A name as the clients of one VPC ask for it, null for those in none. */
    private record Question(DnsClientVpcSource.ClientVpc vpc, String name) {}

    private record Answered(DnsAnswer answer, long end) {}

    private final LongSupplier nanoTime;
    private final Map<Question, Map<Integer, Answered>> names = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Question, Map<Integer, Answered>> eldest) {
            return size() > MAX_NAMES;
        }
    };

    ResolverCache(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** An empty cache with the same clock. */
    ResolverCache emptied() {
        return new ResolverCache(nanoTime);
    }

    /** Drops what the clients in the VPCs of {@code accountId} asked. */
    synchronized void forget(String accountId) {
        names.keySet().removeIf(question -> question.vpc() != null
                && accountId.equals(question.vpc().accountId()));
    }

    /**
     * What a client in {@code vpc} is answered: {@code current}, which the records say now, or when they no longer hold
     * the name, their last answer with the seconds that are left of its TTL.
     */
    synchronized Optional<DnsAnswer> through(DnsClientVpcSource.ClientVpc vpc, String name, int type,
                                             Optional<DnsAnswer> current) {
        long now = nanoTime.getAsLong();
        Question question = new Question(vpc, DomainNames.asciiLowerCase(name));
        if (current.isPresent() && !current.orElseThrow().isEmpty()) {
            names.computeIfAbsent(question, asked -> new HashMap<>()).put(type, new Answered(current.orElseThrow(),
                    now + TimeUnit.SECONDS.toNanos(current.orElseThrow().ttlSeconds())));
            return current;
        }
        Map<Integer, Answered> types = names.get(question);
        if (types == null) {
            return current;
        }
        types.values().removeIf(answered -> answered.end() - now <= 0);
        if (types.isEmpty()) {
            names.remove(question);
            return current;
        }
        Answered last = types.get(type);
        if (last != null) {
            long left = TimeUnit.NANOSECONDS.toSeconds(last.end() - now - 1) + 1;
            return Optional.of(last.answer().fromCache((int) left));
        }
        // Another type of the name is still answered, so the name is not gone for this one either.
        return current.filter(answer -> answer.nameExists() && answer.responseCode() == 0)
                .or(() -> Optional.of(DnsAnswer.noData()));
    }
}
