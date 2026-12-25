package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.route53.model.CidrCollection;
import io.floci.aws.services.route53.model.CidrCollectionChange;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The CIDR collections of each account: named locations of CIDR blocks, which the records of IP-based routing answer
 * for (https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/routing-policy-ipbased.html). {@link Route53Service}
 * calls it under its own lock.
 */
final class Route53CidrCollections {

    private static final int MAX_COLLECTIONS = 5;
    private static final int MAX_BLOCKS = 1000;
    private static final Pattern NAME = Pattern.compile("[0-9A-Za-z_\\-]{1,64}");
    private static final Pattern LOCATION = Pattern.compile("[0-9A-Za-z_\\-]{1,16}");
    private static final Pattern CALLER_REFERENCE = Pattern.compile("\\p{ASCII}{1,64}");

    private final AccountAwareStorageBackend<CidrCollection> collections;

    Route53CidrCollections(AccountAwareStorageBackend<CidrCollection> collections) {
        this.collections = collections;
    }

    CidrCollection create(String name, String callerReference) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw invalid("Name must contain between 1 and 64 letters, digits, hyphens and underscores.");
        }
        if (callerReference == null || !CALLER_REFERENCE.matcher(callerReference).matches()) {
            throw invalid("CallerReference must contain between 1 and 64 ASCII characters.");
        }
        List<CidrCollection> held = all();
        Optional<CidrCollection> named = held.stream().filter(each -> each.name().equals(name)).findFirst();
        if (named.isPresent()) {
            if (named.get().callerReference().equals(callerReference)) {
                return named.get();
            }
            throw new AwsException("CidrCollectionAlreadyExistsException", "A CIDR collection with the name " + name
                    + " and a different caller reference already exists.", 400);
        }
        if (held.size() >= MAX_COLLECTIONS) {
            throw limitExceeded("The account has " + MAX_COLLECTIONS + " CIDR collections, the most it can have.");
        }
        CidrCollection collection =
                new CidrCollection(UUID.randomUUID().toString(), name, callerReference, 1, Map.of());
        collections.put(collection.id(), collection);
        return collection;
    }

    CidrCollection get(String id) {
        return collections.get(id).orElseThrow(() -> new AwsException("NoSuchCidrCollectionException",
                "No CIDR collection found with ID: " + id, 404));
    }

    /** The caller's collections, by their IDs. */
    List<CidrCollection> all() {
        return collections.scan(id -> true).stream().sorted(Comparator.comparing(CidrCollection::id)).toList();
    }

    /**
     * Makes all of the changes or none. A block belongs to one location, and what the request takes away goes first, so
     * that it can move a block from one location to another.
     *
     * @param version the version the collection must have, or null for any
     */
    void change(String id, Long version, List<CidrCollectionChange> changes) {
        CidrCollection collection = get(id);
        if (changes.isEmpty() || changes.stream().mapToInt(change -> change.blocks().size()).sum() > MAX_BLOCKS) {
            throw invalid("Changes must contain at least one change, and at most " + MAX_BLOCKS + " CIDR blocks.");
        }
        List<CidrCollectionChange> valid = validated(changes);
        if (version != null && version != collection.version()) {
            throw new AwsException("CidrCollectionVersionMismatchException", "The CIDR collection has version "
                    + collection.version() + ", not " + version + ".", 409);
        }
        Map<String, String> blocks = new TreeMap<>(collection.blocks());
        valid.stream().filter(change -> !change.puts())
                .forEach(change -> change.blocks().forEach(block -> blocks.remove(block, change.location())));
        putAll(collection, valid.stream().filter(CidrCollectionChange::puts).toList(), blocks);
    }

    /** Leaves the collection with the blocks of {@code locations} and no others. */
    void replace(String id, List<CidrCollectionChange> locations) {
        putAll(get(id), validated(locations), new TreeMap<>());
    }

    private void putAll(CidrCollection collection, List<CidrCollectionChange> puts, Map<String, String> blocks) {
        puts.forEach(change -> change.blocks().forEach(block -> put(blocks, block, change.location())));
        if (blocks.size() > MAX_BLOCKS) {
            throw limitExceeded("A CIDR collection can have at most " + MAX_BLOCKS + " CIDR blocks.");
        }
        collections.put(collection.id(), new CidrCollection(collection.id(), collection.name(),
                collection.callerReference(), collection.version() + 1, blocks));
    }

    private static void put(Map<String, String> blocks, String block, String location) {
        String holder = blocks.putIfAbsent(block, location);
        if (holder != null && !holder.equals(location)) {
            throw new AwsException("CidrBlockInUseException", "The CIDR block " + block + " is already in the location "
                    + holder + ".", 400);
        }
    }

    private static List<CidrCollectionChange> validated(List<CidrCollectionChange> changes) {
        return changes.stream().map(Route53CidrCollections::validated).toList();
    }

    private static CidrCollectionChange validated(CidrCollectionChange change) {
        if (change.location() == null || !LOCATION.matcher(change.location()).matches()) {
            throw invalid("LocationName must contain between 1 and 16 letters, digits, hyphens and underscores.");
        }
        if (change.blocks().isEmpty()) {
            throw invalid("CidrList must contain at least one CIDR block.");
        }
        return new CidrCollectionChange(change.location(), change.puts(),
                change.blocks().stream().map(Route53CidrCollections::block).toList());
    }

    /** "For IPv4, you can use CIDR blocks between 1 and 24 bits of length", for IPv6 between 1 and 48. */
    private static String block(String cidr) {
        String block = CidrCanonicalizer.canonicalize(cidr)
                .orElseThrow(() -> invalid(cidr + " is not a CIDR block."));
        int longest = block.contains(":") ? 48 : 24;
        if (prefixLength(block) < 1 || prefixLength(block) > longest) {
            throw invalid("The CIDR block " + cidr + " must have a prefix length between 1 and " + longest + ".");
        }
        return block;
    }

    void delete(String id) {
        collections.delete(id);
    }

    /**
     * The location with the longest CIDR block around the client, if any has one: a client that is known by a shorter
     * block than the collection's "will not match".
     *
     * @param client the CIDR block a query comes from, or null when that is not known
     */
    Optional<String> locationOf(String account, String id, String client) {
        if (id == null || client == null) {
            return Optional.empty();
        }
        return collections.getForAccount(account, id).flatMap(collection -> collection.blocks().entrySet().stream()
                .filter(block -> CidrCanonicalizer.containsBlock(block.getKey(), client))
                .max(Comparator.comparingInt(block -> prefixLength(block.getKey()))).map(Map.Entry::getValue));
    }

    /** The CIDR block of a query that gives {@code bits} bits of {@code address}, or null without an address. */
    static String client(String address, Integer bits) {
        return address == null ? null : address + "/" + (bits != null ? bits : address.contains(":") ? 128 : 32);
    }

    private static int prefixLength(String block) {
        return Integer.parseInt(block.substring(block.indexOf('/') + 1));
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInput", message, 400);
    }

    private static AwsException limitExceeded(String message) {
        return new AwsException("LimitsExceeded", message, 400);
    }
}
