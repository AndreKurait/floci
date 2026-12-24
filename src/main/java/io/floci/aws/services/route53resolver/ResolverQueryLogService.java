package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

import static io.floci.aws.services.route53resolver.Route53ResolverService.INVALID_PARAMETER;

/**
 * Resolver query logging: where the DNS queries of the associated VPCs are to be logged. The configurations and their
 * associations are kept as they are made; Floci writes no log of the queries its DNS server answers.
 *
 * @see <a href="https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/resolver-query-logs.html">Query logging</a>
 */
@ApplicationScoped
public class ResolverQueryLogService {

    private static final Pattern NAME = Pattern.compile("(?!^[0-9]+$)([a-zA-Z0-9\\-_' ']{1,64})");
    /** The services a log goes to, by the name the {@code Destination} filter has for each. */
    private static final Map<String, String> DESTINATIONS = Map.of("s3", "S3", "logs", "CloudWatchLogs",
            "firehose", "KinesisFirehose");
    private static final List<String> CONFIG_MEMBERS = List.of("Arn", "AssociationCount", "CreationTime",
            "CreatorRequestId", "DestinationArn", "Id", "Name", "OwnerId", "ShareStatus", "Status");
    private static final List<String> ASSOCIATION_MEMBERS = List.of("CreationTime", "Error", "Id",
            "ResolverQueryLogConfigId", "ResourceId", "Status");

    /** Keyed by Region and ID, as an association has no ARN to tell its Region by. */
    private final StorageBackend<String, ObjectNode> associationStore;
    private final Route53ResolverService resolver;

    @Inject
    public ResolverQueryLogService(StorageFactory storage, Route53ResolverService resolver) {
        this(storage.create("route53resolver", "route53resolver-query-log-associations.json",
                new TypeReference<Map<String, ObjectNode>>() { }), resolver);
    }

    /** With its own state in memory, for tests. */
    ResolverQueryLogService(Route53ResolverService resolver) {
        this(new InMemoryStorage<>(), resolver);
    }

    private ResolverQueryLogService(StorageBackend<String, ObjectNode> associationStore,
                                    Route53ResolverService resolver) {
        this.associationStore = associationStore;
        this.resolver = resolver;
    }

    public ObjectNode createConfig(JsonNode request, String region, String accountId) {
        String name = resolver.requireText(request, "Name", INVALID_PARAMETER);
        if (!NAME.matcher(name).matches()) {
            throw invalid("Invalid Name: " + name);
        }
        String token = resolver.requireText(request, "CreatorRequestId", INVALID_PARAMETER);
        String destination = resolver.requireText(request, "DestinationArn", INVALID_PARAMETER);
        if (destinationOf(destination).isEmpty()) {
            throw invalid("DestinationArn must be the ARN of an Amazon S3 bucket, a CloudWatch Logs log group or a "
                    + "Kinesis Data Firehose delivery stream: " + destination);
        }
        JsonNode tags = resolver.validatedTags(request.get("Tags"), INVALID_PARAMETER);
        synchronized (resolver) {
            Optional<ObjectNode> replay = resolver.replayOf(resolver.queryLogConfigs(), request, region);
            if (replay.isPresent()) {
                resolver.requireReplayMatches(replay.get(), request, "Name", "DestinationArn");
                return counted(replay.get(), region);
            }
            String id = resolver.id("rqlc");
            ObjectNode config = resolver.mapper().createObjectNode();
            config.put("Id", id);
            config.put("OwnerId", accountId);
            config.put("Status", "CREATED");
            config.put("ShareStatus", "NOT_SHARED");
            config.put("Arn", AwsArnUtils.Arn.of("route53resolver", region, accountId,
                    Route53ResolverResourceType.RESOLVER_QUERY_LOG_CONFIG.prefix() + id).toString());
            config.put("Name", name);
            config.put("DestinationArn", destination);
            config.put("CreatorRequestId", token);
            config.put("CreationTime", Instant.now().toString());
            resolver.queryLogConfigs().put(id, config);
            resolver.putTags(config, tags);
            return counted(config, region);
        }
    }

    public ObjectNode getConfig(String id, String region) {
        return counted(config(id, region), region);
    }

    /** Deletes the configuration: "you must first disassociate all VPCs from the configuration". */
    public ObjectNode deleteConfig(String id, String region) {
        synchronized (resolver) {
            ObjectNode config = counted(config(id, region), region);
            if (!associationsOf(id, region).isEmpty()) {
                throw new AwsException("InvalidRequestException",
                        "The query logging configuration " + id + " is still associated with a VPC.", 400);
            }
            resolver.queryLogConfigs().delete(id);
            resolver.deleteTags(config);
            config.put("Status", "DELETING");
            return config;
        }
    }

    public ObjectNode listConfigs(JsonNode request, String region) {
        List<ObjectNode> configs = resolver.recordsIn(resolver.queryLogConfigs(), region).stream()
                .map(config -> counted(config, region)).toList();
        Map<String, String> filters = filterFields(CONFIG_MEMBERS);
        filters.put("destination", "Destination");
        configs.forEach(config -> config.put("Destination",
                destinationOf(resolver.text(config, "DestinationArn")).orElse("")));
        List<ObjectNode> found = resolver.filtered(configs, request.get("Filters"), filters, field -> false);
        found.forEach(config -> config.remove("Destination"));
        return page(request, found, configs.size(), CONFIG_MEMBERS, "ResolverQueryLogConfigs");
    }

    public ObjectNode associate(JsonNode request, String region) {
        String configId = resolver.requireText(request, "ResolverQueryLogConfigId", INVALID_PARAMETER);
        String vpcId = resolver.requireText(request, "ResourceId", INVALID_PARAMETER);
        synchronized (resolver) {
            config(configId, region);
            resolver.findVisibleVpc(vpcId, region,
                    () -> new AwsException("ResourceNotFoundException", "Unknown VPC: " + vpcId, 400));
            if (find(configId, vpcId, region).isPresent()) {
                throw new AwsException("ResourceExistsException", "The query logging configuration " + configId
                        + " is already associated with " + vpcId + ".", 400);
            }
            String id = resolver.id("rqlca");
            ObjectNode association = resolver.mapper().createObjectNode();
            association.put("Id", id);
            association.put("ResolverQueryLogConfigId", configId);
            association.put("ResourceId", vpcId);
            association.put("Status", "ACTIVE");
            association.put("Error", "NONE");
            association.put("ErrorMessage", "");
            association.put("CreationTime", Instant.now().toString());
            associationStore.put(region + "|" + id, association);
            return association.deepCopy();
        }
    }

    public ObjectNode disassociate(JsonNode request, String region) {
        String configId = resolver.requireText(request, "ResolverQueryLogConfigId", INVALID_PARAMETER);
        String vpcId = resolver.requireText(request, "ResourceId", INVALID_PARAMETER);
        synchronized (resolver) {
            ObjectNode association = find(configId, vpcId, region).orElseThrow(() -> new AwsException(
                    "ResourceNotFoundException", "The query logging configuration " + configId
                    + " is not associated with " + vpcId + ".", 400));
            associationStore.delete(region + "|" + resolver.text(association, "Id"));
            association.put("Status", "DELETING");
            return association;
        }
    }

    public ObjectNode getAssociation(String id, String region) {
        return associationStore.get(region + "|" + id).map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Unknown query logging configuration association: " + id, 400));
    }

    public ObjectNode listAssociations(JsonNode request, String region) {
        List<ObjectNode> all = associations(region);
        return page(request, resolver.filtered(all, request.get("Filters"), filterFields(ASSOCIATION_MEMBERS),
                field -> false), all.size(), ASSOCIATION_MEMBERS, "ResolverQueryLogConfigAssociations");
    }

    private ObjectNode config(String id, String region) {
        return resolver.require(resolver.queryLogConfigs(), id, "query logging configuration", region);
    }

    private ObjectNode counted(ObjectNode config, String region) {
        ObjectNode answer = config.deepCopy();
        answer.put("AssociationCount", associationsOf(resolver.text(config, "Id"), region).size());
        return answer;
    }

    private List<ObjectNode> associations(String region) {
        return associationStore.scan(key -> key.startsWith(region + "|")).stream().map(ObjectNode::deepCopy).toList();
    }

    private List<ObjectNode> associationsOf(String configId, String region) {
        return associations(region).stream()
                .filter(held -> configId.equals(resolver.text(held, "ResolverQueryLogConfigId"))).toList();
    }

    private Optional<ObjectNode> find(String configId, String vpcId, String region) {
        return associationsOf(configId, region).stream()
                .filter(held -> vpcId.equals(resolver.text(held, "ResourceId"))).findFirst();
    }

    private static Optional<String> destinationOf(String arn) {
        return AwsArnUtils.isArn(arn)
                ? Optional.ofNullable(DESTINATIONS.get(AwsArnUtils.parse(arn).service())) : Optional.empty();
    }

    private static Map<String, String> filterFields(List<String> members) {
        Map<String, String> fields = new HashMap<>();
        members.forEach(member -> fields.put(member.toLowerCase(Locale.ROOT), member));
        return fields;
    }

    /** One page of {@code found} in the order {@code SortBy} and {@code SortOrder} ask for, by ID without them. */
    private ObjectNode page(JsonNode request, List<ObjectNode> found, int total, List<String> sortable, String member) {
        String sortBy = request.hasNonNull("SortBy") ? resolver.text(request, "SortBy") : "Id";
        Route53ResolverService.requireEnum(sortBy, "SortBy", sortable, INVALID_PARAMETER);
        String order = request.hasNonNull("SortOrder") ? resolver.text(request, "SortOrder") : "ASCENDING";
        Route53ResolverService.requireEnum(order, "SortOrder", List.of("ASCENDING", "DESCENDING"), INVALID_PARAMETER);
        Comparator<String> direction = "ASCENDING".equals(order) ? Comparator.naturalOrder()
                : Comparator.reverseOrder();
        Function<ObjectNode, String> cursor = record -> sortKey(record.path(sortBy)) + "|"
                + resolver.text(record, "Id");
        List<ObjectNode> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparing(cursor, direction));
        PaginatedResult<ObjectNode> paged = Pagination.paginate(sorted, cursor,
                Route53ResolverService.pageSize(request.get("MaxResults")), resolver.text(request, "NextToken"),
                member + "|" + sortBy + "|" + order, token -> new AwsException("InvalidNextTokenException",
                        "[RSLVR-00302] Invalid next token: \"" + token + "\", invalid version.", 400), direction);
        ObjectNode result = resolver.mapper().createObjectNode();
        ArrayNode page = result.putArray(member);
        paged.items().forEach(page::add);
        if (paged.nextToken() != null) {
            result.put("NextToken", paged.nextToken());
        }
        result.put("TotalCount", total);
        result.put("TotalFilteredCount", found.size());
        return result;
    }

    private static String sortKey(JsonNode value) {
        return value.isIntegralNumber() ? String.format("%010d", JsonNodes.intValue(value))
                : JsonNodes.asText(value, "");
    }

    private static AwsException invalid(String message) {
        return new AwsException(INVALID_PARAMETER, message, 400);
    }
}
