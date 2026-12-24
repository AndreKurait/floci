package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.route53resolver.Route53ResolverService.INVALID_PARAMETER;

/**
 * Whether Resolver creates the autodefined rules for reverse DNS lookups of a VPC, which it does unless
 * UpdateResolverConfig turns them off. The setting is kept; Floci's DNS server has no such rules.
 *
 * @see <a href="https://docs.aws.amazon.com/Route53/latest/APIReference/API_route53resolver_ResolverConfig.html">
 * ResolverConfig</a>
 */
@ApplicationScoped
public class ResolverConfigService {

    private static final Map<String, String> STATES = Map.of("ENABLE", "ENABLED", "DISABLE", "DISABLED",
            "USE_LOCAL_RESOURCE_SETTING", "USE_LOCAL_RESOURCE_SETTING");

    /** The configurations UpdateResolverConfig changed, by Region and VPC. */
    private final StorageBackend<String, ObjectNode> configStore;
    private final Route53ResolverService resolver;

    @Inject
    public ResolverConfigService(StorageFactory storage, Route53ResolverService resolver) {
        this(storage.create("route53resolver", "route53resolver-resolver-configs.json",
                new TypeReference<Map<String, ObjectNode>>() { }), resolver);
    }

    /** With its own state in memory, for tests. */
    ResolverConfigService(Route53ResolverService resolver) {
        this(new InMemoryStorage<>(), resolver);
    }

    private ResolverConfigService(StorageBackend<String, ObjectNode> configStore, Route53ResolverService resolver) {
        this.configStore = configStore;
        this.resolver = resolver;
    }

    public ObjectNode get(String vpcId, String region, String accountId) {
        if (vpcId == null || vpcId.isBlank()) {
            throw new AwsException(INVALID_PARAMETER, "ResourceId is required", 400);
        }
        Vpc vpc = resolver.findVisibleVpc(vpcId, region,
                () -> new AwsException("ResourceNotFoundException", "Unknown VPC: " + vpcId, 400));
        Optional<ObjectNode> set = configStore.get(region + "|" + vpcId);
        if (set.isPresent()) {
            return set.get().deepCopy();
        }
        ObjectNode config = resolver.mapper().createObjectNode();
        config.put("Id", "rslvr-rc-" + Route53ResolverService.deterministicHex(region + "|" + vpcId, 16));
        config.put("ResourceId", vpcId);
        config.put("OwnerId", vpc != null ? vpc.getOwnerId() : accountId);
        config.put("AutodefinedReverse", "ENABLED");
        return config;
    }

    /** The VPC the configuration {@code configId} is of, when UpdateResolverConfig has made it. */
    public Optional<String> configuredVpc(String configId, String region) {
        return configStore.scan(key -> key.startsWith(region + "|")).stream()
                .filter(config -> configId.equals(resolver.text(config, "Id")))
                .map(config -> resolver.text(config, "ResourceId")).findFirst();
    }

    public ObjectNode update(JsonNode request, String region, String accountId) {
        String flag = resolver.requireText(request, "AutodefinedReverseFlag", INVALID_PARAMETER);
        Route53ResolverService.requireEnum(flag, "AutodefinedReverseFlag",
                STATES.keySet().stream().sorted().toList(), INVALID_PARAMETER);
        ObjectNode config = get(resolver.text(request, "ResourceId"), region, accountId);
        config.put("AutodefinedReverse", STATES.get(flag));
        configStore.put(region + "|" + resolver.text(config, "ResourceId"), config);
        return config.deepCopy();
    }

    public ObjectNode list(JsonNode request, String region) {
        List<ObjectNode> configs = configStore.scan(key -> key.startsWith(region + "|")).stream()
                .sorted(Comparator.comparing(config -> resolver.text(config, "Id"))).toList();
        return resolver.page(configs, config -> resolver.text(config, "Id"),
                Route53ResolverService.pageSize(request.get("MaxResults"), 5, 100, 100, INVALID_PARAMETER),
                resolver.text(request, "NextToken"), "resolver-configs", "ResolverConfigs", ArrayNode::add);
    }
}
