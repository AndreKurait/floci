package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The insights and custom actions an account makes in a Region, each as the API gives it out, by its ARN. */
@ApplicationScoped
public class SecurityHubResources implements Resettable {

    private static final int MAX_PAGE = 100;

    private final AccountAwareStorageBackend<ObjectNode> resources;
    private final RegionResolver regionResolver;

    @Inject
    public SecurityHubResources(StorageFactory storageFactory, RegionResolver regionResolver) {
        this.resources = storageFactory.create("securityhub", "securityhub-resources.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.regionResolver = regionResolver;
    }

    String arn(String region, SecurityHubResourceType type, String id) {
        return regionResolver.buildArn("securityhub", region, type.resource(id));
    }

    /** The caller's resources of the type in the Region, in the order of their ARNs, which the member {@code arn} has. */
    List<ObjectNode> list(String region, SecurityHubResourceType type, String arn) {
        String prefix = arn(region, type, "");
        return resources.scan(key -> key.startsWith(prefix)).stream().map(ObjectNode::deepCopy)
                .sorted(Comparator.comparing(resource -> JsonNodes.asText(resource.path(arn)))).toList();
    }

    /** Refuses the ARN of another account's, another Region's or another type's resource like that of none. */
    ObjectNode require(String region, SecurityHubResourceType type, String arn) {
        return Optional.of(arn).filter(key -> key.startsWith(arn(region, type, ""))).flatMap(resources::get)
                .map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", arn + " was not found.", 404));
    }

    /** A page of the resources the request's member {@code arns} names, or of all when it names none. */
    PaginatedResult<ObjectNode> page(String region, SecurityHubResourceType type, String arn, JsonNode request,
                                     String arns) {
        List<ObjectNode> named = request.path(arns).valueStream().map(JsonNodes::asText).distinct().sorted()
                .map(each -> require(region, type, each)).toList();
        return Pagination.paginate(named.isEmpty() ? list(region, type, arn) : named,
                resource -> JsonNodes.asText(resource.path(arn)),
                Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException"),
                Pagination.parseNextToken(request, "NextToken", "InvalidInputException"), MAX_PAGE,
                "InvalidInputException");
    }

    void put(String arn, ObjectNode resource) {
        resources.put(arn, resource);
    }

    void delete(String arn) {
        resources.delete(arn);
    }

    @Override
    public void clear() {
        resources.clear();
    }
}
