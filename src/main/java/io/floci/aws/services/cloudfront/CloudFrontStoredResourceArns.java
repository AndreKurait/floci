package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * What IAM asks CloudFront of the resources a request names: the ARN of a key value store by its name, of a
 * distribution tenant or a connection group by its name, its id or its ARN, as the calls taking an {@code Identifier}
 * find it, or by a domain or the routing endpoint it answers for; and the tags of any resource CloudFront tags.
 */
@ApplicationScoped
public class CloudFrontStoredResourceArns implements StoredResourceArns {

    private final CloudFrontService cloudFront;
    private final CloudFrontKeyValueStoreService keyValueStores;

    @Inject
    public CloudFrontStoredResourceArns(CloudFrontService cloudFront, CloudFrontKeyValueStoreService keyValueStores) {
        this.cloudFront = cloudFront;
        this.keyValueStores = keyValueStores;
    }

    @Override
    public String namespace() {
        return "cloudfront";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1) {
            return Optional.empty();
        }
        String name = names.getFirst();
        return switch (ArnResourcePrefix.forStem(CloudFrontResourceType.values(), type)) {
            case KEY_VALUE_STORE -> keyValueStores.findArn(name);
            case DISTRIBUTION_TENANT -> held(() -> cloudFront.getDistributionTenant(name).getArn());
            case CONNECTION_GROUP -> held(() -> cloudFront.getConnectionGroup(name).getArn());
            case null, default -> Optional.empty();
        };
    }

    /** The connection group a {@code RoutingEndpoint} is of and the distribution tenant a {@code Domain} is of. */
    @Override
    public List<String> through(String member, String value, String region) {
        return switch (member) {
            case "RoutingEndpoint" -> held(() -> cloudFront.getConnectionGroupByRoutingEndpoint(value).getArn())
                    .stream().toList();
            case "Domain" -> cloudFront.distributionTenantArnsByDomain(value);
            default -> List.of();
        };
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return keyValueStores.storedTags(arn);
    }

    /** The ARN CloudFront answers with; empty where it answers that there is no such resource. */
    private static Optional<String> held(Supplier<String> arn) {
        try {
            return Optional.of(arn.get());
        } catch (AwsException none) {
            return Optional.empty();
        }
    }
}
