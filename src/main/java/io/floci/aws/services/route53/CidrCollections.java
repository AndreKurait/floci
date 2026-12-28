package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.route53.model.CidrCollection;
import io.floci.aws.services.route53.model.CidrRoutingConfig;
import tools.jackson.core.type.TypeReference;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * The CIDR collections IP-based record sets route by
 * (https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/routing-policy-ipbased.html). {@link Route53Service}
 * calls it under its own lock, since a collection and the record sets naming it are checked against each other.
 */
public final class CidrCollections {

    public static final String PUT = "PUT";
    /** The default quotas of an account's collections and of a collection's blocks. */
    private static final int MAX_COLLECTIONS = 5;
    private static final int MAX_BLOCKS = 1000;
    /** The changes one request may make: AWS refuses more, although its model allows 1000. */
    static final int MAX_CHANGES = 100;
    private static final int PAGE_SIZE = 100;
    /** AWS refuses a longer token, although its model allows 1024 characters. */
    private static final int MAX_TOKEN_LENGTH = 256;
    /** The longest prefixes a block may have; a zero bit block is the default location. */
    private static final int MAX_IPV4_PREFIX = 24;
    private static final int MAX_IPV6_PREFIX = 48;

    /** A change of the blocks of one location. */
    public record Change(String locationName, String action, List<String> blocks) {
    }

    /** A block and the location holding it. */
    record Block(String block, String locationName) {
    }

    private final AccountAwareStorageBackend<CidrCollection> collections;
    private final RegionResolver regions;
    private final SignedMarkers tokens = new SignedMarkers(MAX_TOKEN_LENGTH);

    CidrCollections(StorageFactory factory, RegionResolver regions) {
        this.collections = factory.create("route53", "route53-cidr-collections.json",
                new TypeReference<Map<String, CidrCollection>>() {});
        this.regions = regions;
    }

    /** Creates the collection, or answers the one an earlier request with the same name and reference created. */
    CidrCollection create(String name, String callerReference) {
        List<CidrCollection> held = collections.scan(id -> true);
        Optional<CidrCollection> existing = held.stream()
                .filter(collection -> name.equals(collection.name())).findFirst();
        if (existing.isPresent()) {
            if (!existing.get().callerReference().equals(callerReference)) {
                throw new AwsException("CidrCollectionAlreadyExistsException", null, 400);
            }
            return existing.get();
        }
        if (held.size() >= MAX_COLLECTIONS) {
            throw limitExceeded("The account has " + MAX_COLLECTIONS + " CIDR collections, the most it can have.");
        }
        String id = UUID.randomUUID().toString();
        CidrCollection collection = new CidrCollection(id, arn(id), name, callerReference, 1, Map.of());
        collections.put(id, collection);
        return collection;
    }

    String arn(String id) {
        return regions.buildGlobalArn("route53", "", Route53ResourceType.CIDR_COLLECTION.resource(id));
    }

    /**
     * Makes every change or none, against {@code expectedVersion} when the request names one. What the request takes
     * away goes first, so that it can move a block from one location to another.
     */
    void change(String id, Long expectedVersion, List<Change> changes) {
        if (changes.stream().mapToInt(change -> change.blocks().size()).sum() > MAX_BLOCKS) {
            throw Route53RequestShapes.invalidInput("A request can change at most " + MAX_BLOCKS + " CIDR blocks.");
        }
        List<Change> checked = canonical(changes);
        CidrCollection collection = require(id);
        if (expectedVersion != null && expectedVersion != collection.version()) {
            throw new AwsException("CidrCollectionVersionMismatchException", null, 409);
        }
        Map<String, String> locations = new HashMap<>(collection.locationsByBlock());
        checked.stream().filter(change -> !PUT.equals(change.action()))
                .forEach(change -> change.blocks().forEach(block -> locations.remove(block, change.locationName())));
        checked.stream().filter(change -> PUT.equals(change.action())).forEach(change -> put(locations, change, null));
        store(collection, locations);
    }

    /** Leaves the collection with the blocks a template's {@code locations} put and no others. */
    void replace(String id, List<Change> locations) {
        for (Change location : locations) {
            Route53RequestShapes.requireMember("ListCidrBlocks", "LocationName", location.locationName());
            if (location.blocks().isEmpty()) {
                throw Route53RequestShapes.invalidInput("CidrList must contain at least one CIDR block.");
            }
        }
        Map<String, String> held = new HashMap<>();
        canonical(locations).forEach(location -> put(held, location, "The CIDR block %s is already in the location %s."));
        store(require(id), held);
    }

    private static List<Change> canonical(List<Change> changes) {
        return changes.stream().map(change -> new Change(change.locationName(), change.action(),
                change.blocks().stream().map(CidrCollections::canonicalBlock).toList())).toList();
    }

    /** Gives {@code locations} the blocks of {@code change}. The API refuses a block of another without a message. */
    private static void put(Map<String, String> locations, Change change, String refusal) {
        for (String block : change.blocks()) {
            String holder = locations.putIfAbsent(block, change.locationName());
            if (holder != null && !holder.equals(change.locationName())) {
                throw new AwsException("CidrBlockInUseException",
                        refusal == null ? null : refusal.formatted(block, holder), 400);
            }
        }
    }

    private void store(CidrCollection collection, Map<String, String> locations) {
        if (locations.size() > MAX_BLOCKS) {
            throw limitExceeded("A CIDR collection can have at most " + MAX_BLOCKS + " CIDR blocks.");
        }
        collections.put(collection.id(), collection.withBlocks(locations));
    }

    /**
     * Deletes a collection that, as {@code routed} says, no record set names.
     *
     * @param withBlocks whether the collection goes with its blocks, which the API wants to be gone first
     */
    void delete(String id, boolean routed, boolean withBlocks) {
        CidrCollection collection = require(id);
        if (routed || !withBlocks && !collection.locationsByBlock().isEmpty()) {
            throw new AwsException("CidrCollectionInUseException", null, 400);
        }
        collections.delete(id);
    }

    CidrCollection require(String id) {
        return collections.get(id)
                .orElseThrow(() -> new AwsException("NoSuchCidrCollectionException", null, 404));
    }

    PaginatedResult<CidrCollection> list(String maxResults, String token) {
        return page(collections.scan(id -> true), CidrCollection::id, maxResults, token, "collections");
    }

    PaginatedResult<String> locations(String id, String maxResults, String token) {
        List<String> names = require(id).locationsByBlock().values().stream().distinct().toList();
        return page(names, Function.identity(), maxResults, token, "locations:" + id);
    }

    /** The blocks of the collection, or of its {@code locationName} when one is given. */
    PaginatedResult<Block> blocks(String id, String locationName, String maxResults, String token) {
        List<Block> blocks = require(id).locationsByBlock().entrySet().stream()
                .filter(held -> locationName == null || locationName.equals(held.getValue()))
                .map(held -> new Block(held.getKey(), held.getValue()))
                .toList();
        return page(blocks, block -> block.locationName() + " " + block.block(), maxResults, token,
                "blocks:" + id + ":" + (locationName == null ? "" : locationName));
    }

    /** Whether {@code routing} names a location of an existing collection, or the default location of one. */
    boolean holds(CidrRoutingConfig routing) {
        return collections.get(routing.collectionId())
                .filter(collection -> CidrRoutingConfig.DEFAULT_LOCATION.equals(routing.locationName())
                        || collection.locationsByBlock().containsValue(routing.locationName()))
                .isPresent();
    }

    /**
     * The location with the longest block around the client, if any has one: a client that is known by a shorter block
     * than the collection's "will not match".
     *
     * @param client the CIDR block a query comes from, or null when that is not known
     */
    Optional<String> locationOf(String account, String id, String client) {
        if (id == null || client == null) {
            return Optional.empty();
        }
        return collections.getForAccount(account, id).flatMap(collection -> collection.locationsByBlock().entrySet()
                .stream().filter(held -> CidrCanonicalizer.containsBlock(held.getKey(), client))
                .max(Comparator.comparingInt(held -> prefixLength(held.getKey()))).map(Map.Entry::getValue));
    }

    /** The CIDR block of a query that gives {@code bits} bits of {@code address}, or null without an address. */
    static String client(String address, Integer bits) {
        return address == null ? null : address + "/" + (bits != null ? bits : address.contains(":") ? 128 : 32);
    }

    private static int prefixLength(String block) {
        return Integer.parseInt(block.substring(block.indexOf('/') + 1));
    }

    private <T> PaginatedResult<T> page(List<T> items, Function<T, String> cursorOf, String maxResults, String token,
                                        String list) {
        int limit = pageSize(maxResults);
        if (token != null) {
            Route53RequestShapes.requireMember("ListCidrCollections", "NextToken", token);
            Route53RequestShapes.requireLength("nextToken", token, MAX_TOKEN_LENGTH);
        }
        return Pagination.slice(items.stream().sorted(Comparator.comparing(cursorOf)).toList(), cursorOf, limit, token,
                tokens, regions.getAccountId() + ":" + list + ":", refused -> Route53RequestShapes.invalidInput(null));
    }

    private static int pageSize(String maxResults) {
        if (maxResults == null) {
            return PAGE_SIZE;
        }
        BigInteger requested;
        try {
            requested = new BigInteger(maxResults);
        } catch (NumberFormatException e) {
            throw Route53RequestShapes.invalidInput("Max items must be a positive integer.");
        }
        if (requested.signum() <= 0) {
            throw Route53RequestShapes.invalidInput("Max items must be a positive integer.");
        }
        return requested.min(BigInteger.valueOf(PAGE_SIZE)).intValueExact();
    }

    /** The block in canonical form, refused when its prefix is not one Route 53 takes or it has host bits set. */
    private static String canonicalBlock(String cidr) {
        int slash = cidr.lastIndexOf('/');
        String canonical = CidrCanonicalizer.canonicalize(cidr).orElse(null);
        if (canonical == null) {
            throw invalidBlock(cidr);
        }
        String prefix = canonical.substring(canonical.lastIndexOf('/') + 1);
        boolean ipv6 = canonical.indexOf(':') >= 0;
        String address = canonical.substring(0, canonical.lastIndexOf('/'));
        boolean sameNetwork = ipv6 ? CidrCanonicalizer.sameAddress(address, cidr.substring(0, slash))
                : canonical.equals(cidr);
        int length = Integer.parseInt(prefix);
        if (!sameNetwork || !prefix.equals(cidr.substring(slash + 1)) || length < 1
                || length > (ipv6 ? MAX_IPV6_PREFIX : MAX_IPV4_PREFIX)) {
            throw invalidBlock(cidr);
        }
        return canonical;
    }

    private static AwsException limitExceeded(String message) {
        return new AwsException("LimitsExceeded", message, 400);
    }

    private static AwsException invalidBlock(String cidr) {
        return Route53RequestShapes.invalidInput("Invalid CIDR Prefix: " + cidr);
    }
}
