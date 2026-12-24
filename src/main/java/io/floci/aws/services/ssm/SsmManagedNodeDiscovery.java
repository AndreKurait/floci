package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ssm.model.InstanceInformation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Selection and pagination for the public managed-node discovery API. */
@ApplicationScoped
public class SsmManagedNodeDiscovery {
    private final SsmCommandService managedNodes;
    private final Ec2Service ec2;
    private final RegionResolver regions;

    @Inject
    public SsmManagedNodeDiscovery(SsmCommandService managedNodes, Ec2Service ec2, RegionResolver regions) {
        this.managedNodes = managedNodes;
        this.ec2 = ec2;
        this.regions = regions;
    }

    public PaginatedResult<InstanceInformation> describe(JsonNode request, String region) {
        int limit = SsmJsonDeserialization.optionalInteger(request.path("MaxResults"), 10);
        String limitViolation = SmithyValidationErrors.Violations.WITHOUT_VALUES
                .outOfRange("maxResults", limit, 5, 50);
        if (limitViolation != null) {
            throw SmithyValidationErrors.validationException(limitViolation);
        }
        String token = text(request.path("NextToken"), false);
        SsmInstanceInformationFilters filters = SsmInstanceInformationFilters.parse(request);
        for (String id : filters.values().getOrDefault("InstanceIds", List.of())) {
            managedNodes.requireManagedInstance(id, region);
        }
        String account = regions.getAccountId();
        List<InstanceInformation> selected = managedNodes.describeInstanceInformation(region).stream()
                .filter(node -> ec2.findInstanceForAccount(account, region, node.getInstanceId())
                        .map(instance -> !Set.of("stopped", "shutting-down", "terminated")
                                .contains(instance.getState().getName()))
                        .orElse(true))
                .filter(node -> filters.matches(node, managedNodes.pingStatus(node))).toList();
        ObjectNode scope = JsonNodeFactory.instance.objectNode();
        new TreeMap<>(filters.values()).forEach((key, values) ->
                new TreeSet<>(values).forEach(scope.putArray(key)::add));
        if (filters.matchesNothing()) {
            scope.put("matchesNothing", true);
        }
        String namespace = "ssm-managed-nodes:" + account + ":" + region + ":" + Digests.sha256Hex(scope.toString());
        return Pagination.paginate(selected, InstanceInformation::getInstanceId, limit, token, namespace,
                ignored -> new AwsException("InvalidNextToken", "The specified token isn't valid.", 400));
    }

    private static String text(JsonNode node, boolean required) {
        if (node.isMissingNode() || node.isNull()) {
            if (required) {
                throw invalidValue("Filter keys and values are required.");
            }
            return null;
        }
        if (!node.isTextual()) {
            throw SsmJsonDeserialization.serializationException(node, "a String");
        }
        if (required && node.textValue().isEmpty()) {
            throw invalidValue("Filter keys and values cannot be empty.");
        }
        return node.textValue();
    }

    private static AwsException invalidValue(String message) {
        return new AwsException("InvalidInstanceInformationFilterValue", message, 400);
    }
}
