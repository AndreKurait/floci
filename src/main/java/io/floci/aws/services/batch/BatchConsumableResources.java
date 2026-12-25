package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.batch.model.BatchConsumableResource;
import io.floci.aws.services.batch.model.BatchJob;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * The consumable resources of each account, which jobs wait for
 * (https://docs.aws.amazon.com/batch/latest/userguide/resource-aware-scheduling.html). {@link BatchService} calls it
 * under its own lock.
 */
final class BatchConsumableResources {

    private static final String NON_REPLENISHABLE = "NON_REPLENISHABLE";
    private static final Set<String> TYPES = Set.of("REPLENISHABLE", NON_REPLENISHABLE);
    private static final long TOKEN_MILLIS = Duration.ofHours(8).toMillis();
    private static final int MAX_PAGE = 100;

    private final AccountAwareStorageBackend<BatchConsumableResource> resources;
    private final RegionResolver regionResolver;
    private final Clock clock;

    BatchConsumableResources(AccountAwareStorageBackend<BatchConsumableResource> resources,
                             RegionResolver regionResolver, Clock clock) {
        this.resources = resources;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /**
     * @param inUse what jobs use of the resource with the given ARN: "If you delete a consumable resource and re-create
     *              it with the same name, it is considered to be the same resource"
     */
    BatchConsumableResource create(JsonNode request, Map<String, String> tags, ToLongFunction<String> inUse) {
        String name = text(request, "consumableResourceName");
        if (name == null || name.isBlank() || name.contains("/") || name.contains(":")) {
            throw client("consumableResourceName is not valid.");
        }
        String type = Optional.ofNullable(text(request, "resourceType")).orElse("REPLENISHABLE");
        if (!TYPES.contains(type)) {
            throw client("resourceType must be REPLENISHABLE or NON_REPLENISHABLE.");
        }
        String region = regionResolver.getRegion();
        String arn = arn(regionResolver.getAccountId(), region, name);
        if (resources.get(arn).isPresent()) {
            throw new AwsException("ClientException", "Object already exists", 409);
        }
        BatchConsumableResource resource = new BatchConsumableResource(name, arn, region, type,
                quantity(request, "totalQuantity"), inUse.applyAsLong(arn), clock.millis(), tags, Map.of());
        resources.put(arn, resource);
        return resource;
    }

    /** The caller's resource in the request's Region that the request's {@code consumableResource} names. */
    BatchConsumableResource require(JsonNode request) {
        String reference = text(request, "consumableResource");
        if (reference == null || reference.isBlank()) {
            throw client("consumableResource is required.");
        }
        return find(arn(regionResolver.getAccountId(), regionResolver.getRegion(), reference))
                .orElseThrow(() -> client("Consumable resource not found: " + reference));
    }

    Optional<BatchConsumableResource> find(String arn) {
        return resources.get(arn).filter(resource -> regionResolver.getRegion().equals(resource.region()));
    }

    /**
     * Sets, raises or lowers the total. "If there are units in use, Batch reduces the available quantity immediately
     * and, as jobs finish, Batch reduces the total (available) quantity so that it eventually arrives at the new
     * number"
     * (https://docs.aws.amazon.com/batch/latest/userguide/resource-aware-scheduling-how-to-update-quantity.html).
     */
    BatchConsumableResource update(JsonNode request) {
        BatchConsumableResource resource = require(request);
        String operation = Optional.ofNullable(text(request, "operation")).orElse("SET");
        long quantity = quantity(request, "quantity");
        long total = switch (operation) {
            case "SET" -> request.hasNonNull("quantity") ? quantity : resource.totalQuantity();
            case "ADD" -> resource.totalQuantity() > Long.MAX_VALUE - quantity ? Long.MAX_VALUE
                    : resource.totalQuantity() + quantity;
            case "REMOVE" -> Math.max(0, resource.totalQuantity() - quantity);
            default -> throw client("operation must be SET, ADD or REMOVE.");
        };
        String token = text(request, "clientToken");
        if (token == null) {
            return put(resource.withQuantities(total, resource.inUseQuantity()));
        }
        if (token.isEmpty() || token.length() > 64) {
            throw client("clientToken must contain between 1 and 64 characters.");
        }
        long now = clock.millis();
        Map<String, Long> updates = new LinkedHashMap<>(resource.updates());
        updates.values().removeIf(made -> made <= now - TOKEN_MILLIS);
        if (updates.putIfAbsent(token + " " + operation + " " + quantity, now) != null) {
            return resource;
        }
        return put(resource.withQuantities(total, resource.inUseQuantity()).withUpdates(updates));
    }

    void putTags(BatchConsumableResource resource, Map<String, String> tags) {
        put(resource.withTags(tags));
    }

    /** Works while jobs use the resource, and a job that needs it waits until it is there again. */
    void delete(JsonNode request) {
        resources.delete(require(request).arn());
    }

    PaginatedResult<BatchConsumableResource> list(JsonNode request) {
        List<String> names = filterValues(request, Set.of("CONSUMABLE_RESOURCE_NAME")).values().stream().findFirst()
                .orElse(null);
        List<BatchConsumableResource> named = resources.scan(arn -> true).stream()
                .filter(resource -> regionResolver.getRegion().equals(resource.region()))
                .filter(resource -> names == null
                        || names.stream().anyMatch(name -> matchesName(resource.name(), name)))
                .sorted(Comparator.comparing(BatchConsumableResource::arn)).toList();
        return page(named, BatchConsumableResource::arn, request);
    }

    /** The values of each filter of the request, whose names are among {@code allowed}. */
    static Map<String, List<String>> filterValues(JsonNode request, Set<String> allowed) {
        Map<String, List<String>> values = new LinkedHashMap<>();
        request.path("filters").valueStream().forEach(filter -> {
            String name = text(filter, "name");
            if (name == null || !allowed.contains(name)) {
                throw client("Unsupported filter: " + name);
            }
            values.put(name, filter.path("values").valueStream().map(JsonNodes::asText).toList());
        });
        return values;
    }

    /** Whether a filter value is the name in any letter case, or, before an asterisk, its beginning. */
    static boolean matchesName(String name, String value) {
        return value.endsWith("*") ? name.regionMatches(true, 0, value, 0, value.length() - 1)
                : name.equalsIgnoreCase(value);
    }

    static <T> PaginatedResult<T> page(List<T> sorted, Function<T, String> cursorOf, JsonNode request) {
        return Pagination.paginate(sorted, cursorOf, Pagination.parseMaxResults(request, "maxResults",
                "ClientException"), Pagination.parseNextToken(request, "nextToken", "ClientException"), MAX_PAGE,
                "ClientException");
    }

    /** How much a job, with all its nodes, needs of each resource, by its ARN: nothing at all for most jobs. */
    Map<String, Long> neededBy(BatchJob job) {
        Map<String, Long> needed = new TreeMap<>();
        addNeeded(needed, job, job.getConsumableResourceProperties());
        if (job.getNodeExecutions() != null) {
            job.getNodeExecutions().forEach(node -> addNeeded(needed, job, node.getConsumableResourceProperties()));
        }
        return needed;
    }

    private void addNeeded(Map<String, Long> needed, BatchJob job, Map<String, Object> properties) {
        for (Map<String, Object> each : BatchJobDefinitionSettings.consumableResources(properties)) {
            long quantity = ((Number) each.get("quantity")).longValue();
            if (quantity > 0) {
                needed.merge(arn(job.getAccountId(), job.getRegion(), (String) each.get("consumableResource")),
                        quantity, (a, b) -> a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b);
            }
        }
    }

    /** Takes all that is needed, or nothing: false when one of the resources has too little left, or isn't there. */
    boolean take(BatchJob job, Map<String, Long> needed) {
        String account = job.getAccountId();
        for (Map.Entry<String, Long> each : needed.entrySet()) {
            if (resources.getForAccount(account, each.getKey())
                    .filter(resource -> resource.region().equals(job.getRegion())
                            && resource.totalQuantity() - resource.inUseQuantity() >= each.getValue())
                    .isEmpty()) {
                return false;
            }
        }
        needed.forEach((arn, quantity) -> resources.getForAccount(account, arn).ifPresent(resource ->
                resources.putForAccount(account, arn, resource.withQuantities(resource.totalQuantity(),
                        resource.inUseQuantity() + quantity))));
        return true;
    }

    /** Ends the use of what a job took. Of a resource that isn't replenished the job has used it up. */
    void release(String account, Map<String, Long> taken) {
        taken.forEach((arn, quantity) -> resources.getForAccount(account, arn).ifPresent(resource ->
                resources.putForAccount(account, arn, resource.withQuantities(
                        NON_REPLENISHABLE.equals(resource.resourceType())
                                ? Math.max(0, resource.totalQuantity() - quantity) : resource.totalQuantity(),
                        Math.max(0, resource.inUseQuantity() - quantity)))));
    }

    /** A total below what jobs use is reached as they end. */
    static long total(BatchConsumableResource resource) {
        return Math.max(resource.totalQuantity(), resource.inUseQuantity());
    }

    static long available(BatchConsumableResource resource) {
        return total(resource) - resource.inUseQuantity();
    }

    private String arn(String account, String region, String reference) {
        return AwsArnUtils.looksLikeArn(reference) ? reference : regionResolver.buildArn("batch", region, account,
                BatchResourceType.CONSUMABLE_RESOURCE.resource(reference));
    }

    private BatchConsumableResource put(BatchConsumableResource resource) {
        resources.put(resource.arn(), resource);
        return resource;
    }

    private static long quantity(JsonNode request, String member) {
        JsonNode value = request.path(member);
        if (!request.hasNonNull(member)) {
            return 0;
        }
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw client(member + " must be a number of at least 0.");
        }
        return value.longValue();
    }

    private static String text(JsonNode node, String member) {
        return node.hasNonNull(member) ? JsonNodes.asText(node.path(member)) : null;
    }

    private static AwsException client(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
