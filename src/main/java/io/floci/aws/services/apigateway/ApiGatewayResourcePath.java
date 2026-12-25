package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;

import java.util.List;
import java.util.Optional;

/**
 * What an API Gateway ARN names: its Region and the segments of its resource path, {@code restapis}, the API's id,
 * {@code stages} and the stage's name.
 */
public record ApiGatewayResourcePath(String region, List<String> segments) {

    /**
     * The path of {@code arn} where it names a resource {@code account} may hold: empty for no ARN, one of another
     * service or account, or one naming no Region or no resource of a collection.
     */
    public static Optional<ApiGatewayResourcePath> of(String arn, String account) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no API Gateway resource.
            return Optional.empty();
        }
        List<String> path = List.of(parsed.resource().split("/", -1));
        if (!"apigateway".equals(parsed.service()) || parsed.region().isBlank() || path.size() < 3
                || !path.getFirst().isEmpty() || path.get(2).isEmpty()
                || !(parsed.accountId().isEmpty() || parsed.accountId().equals(account))) {
            return Optional.empty();
        }
        return Optional.of(new ApiGatewayResourcePath(parsed.region(), path.subList(1, path.size())));
    }

    /** The collection the path starts with, as the ARN's format names it; null for one that names no category. */
    public ApiGatewayResourceType kind() {
        return ApiGatewayResourceType.forSegment(segments.getFirst());
    }

    /** The id or name of the resource of that collection. */
    public String id() {
        return segments.get(1);
    }

    /** Whether the path ends in that resource, naming nothing below it. */
    public boolean endsThere() {
        return segments.size() == 2;
    }

    /** The id or name of the resource right below it in {@code collection}; empty where the path names another. */
    public Optional<String> below(ApiGatewayResourceType collection) {
        return segments.size() == 4 && collection.segment().equals(segments.get(2)) && !segments.get(3).isEmpty()
                ? Optional.of(segments.get(3)) : Optional.empty();
    }
}
