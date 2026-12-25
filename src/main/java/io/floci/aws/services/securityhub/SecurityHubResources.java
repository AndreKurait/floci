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
import java.util.function.Consumer;

/** The insights, custom actions and automation rules an account makes in a Region, by their ARNs. */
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

    /** The caller's resources of the type in the Region, by their ARNs, which the member {@code arn} has. */
    List<ObjectNode> list(String region, SecurityHubResourceType type, String arn) {
        String prefix = arn(region, type, "");
        return resources.scan(key -> key.startsWith(prefix)).stream().map(ObjectNode::deepCopy)
                .sorted(Comparator.comparing(resource -> JsonNodes.asText(resource.path(arn)))).toList();
    }

    /** The resources of the type of any account in the Region, which only Security Hub itself reads. */
    List<ObjectNode> listOf(String account, String region, SecurityHubResourceType type) {
        String prefix = regionResolver.buildArn("securityhub", region, account, type.resource(""));
        return resources.scanForAccount(account, key -> key.startsWith(prefix));
    }

    Optional<ObjectNode> find(String region, SecurityHubResourceType type, String arn) {
        return Optional.of(arn).filter(key -> key.startsWith(arn(region, type, ""))).flatMap(resources::get)
                .map(ObjectNode::deepCopy);
    }

    /** Refuses the ARN of another account's, another Region's or another type's resource like that of none. */
    ObjectNode require(String region, SecurityHubResourceType type, String arn) {
        return find(region, type, arn)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", arn + " was not found.", 404));
    }

    /** A page of the resources the request's member {@code arns} names, or of all when it names none. */
    PaginatedResult<ObjectNode> page(String region, SecurityHubResourceType type, String arn, JsonNode request,
                                     String arns) {
        List<ObjectNode> named = request.path(arns).valueStream().map(JsonNodes::asText).distinct().sorted()
                .map(each -> require(region, type, each)).toList();
        return page(named.isEmpty() ? list(region, type, arn) : named, arn,
                Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException"),
                Pagination.parseNextToken(request, "NextToken", "InvalidInputException"));
    }

    static PaginatedResult<ObjectNode> page(List<ObjectNode> all, String arn, Integer maxResults, String nextToken) {
        return Pagination.paginate(all, resource -> JsonNodes.asText(resource.path(arn)), maxResults, nextToken,
                MAX_PAGE, "InvalidInputException");
    }

    synchronized void put(String arn, ObjectNode resource) {
        resources.put(arn, resource);
    }

    /**
     * Changes the caller's resource in one step, so that its tags and its settings can change at the same time.
     *
     * @return whether the account has the resource
     */
    synchronized boolean change(String region, SecurityHubResourceType type, String arn, Consumer<ObjectNode> change) {
        Optional<ObjectNode> resource = find(region, type, arn);
        resource.ifPresent(found -> {
            change.accept(found);
            resources.put(arn, found);
        });
        return resource.isPresent();
    }

    synchronized void delete(String arn) {
        resources.delete(arn);
    }

    @Override
    public void clear() {
        resources.clear();
    }
}
