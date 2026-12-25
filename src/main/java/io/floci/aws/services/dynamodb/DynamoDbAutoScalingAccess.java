package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * What DynamoDB asks of Application Auto Scaling for its caller. "To update a replica auto scaling policy with the
 * UpdateTableReplicaAutoScaling API", the caller needs Application Auto Scaling's own actions "in all Regions
 * containing replicas"
 * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html). Each request is
 * decided as the same one made directly, on the scalable target Application Auto Scaling gives it. With IAM enforcement
 * off nothing is checked.
 */
@ApplicationScoped
public class DynamoDbAutoScalingAccess {

    private static final String DYNAMODB = ServicePrincipals.of("dynamodb");

    private final ForwardedRequestAuthorizer requests;
    private final RegionResolver regionResolver;

    @Inject
    public DynamoDbAutoScalingAccess(ForwardedRequestAuthorizer requests, RegionResolver regionResolver) {
        this.requests = requests;
        this.regionResolver = regionResolver;
    }

    /**
     * Refuses a {@code caller} for whom DynamoDB may not make the request {@code operation} in {@code region} for the
     * scalable target of {@code dimension} on {@code resourceId}, or for any of its targets where that is null.
     */
    void require(Caller caller, String operation, String resourceId, String dimension, String region) {
        ObjectNode request = JsonNodeFactory.instance.objectNode()
                .put("ServiceNamespace", DynamoDbReplicaAutoScalingService.NAMESPACE);
        if (resourceId != null) {
            request.put("ResourceId", resourceId).put("ScalableDimension", dimension);
        }
        requests.madeForRefusal(caller, DYNAMODB, "application-autoscaling:" + operation, SentRequest.json(request),
                regionResolver.partitionForRegion(region), region, regionResolver.getAccountId())
                .ifPresent(refusal -> {
                    throw new AwsException("AccessDeniedException", refusal, 400);
                });
    }
}
