package io.floci.aws.services.cloudfront.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * A VPC origin. {@code vpcId} is the VPC of its load balancer or instance and {@code securityGroupId} the group
 * CloudFront has there, neither of which CloudFront tells.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VpcOrigin(String id, String arn, String accountId, String status, Instant createdTime,
                        Instant lastModifiedTime, String etag, VpcOriginEndpointConfig endpointConfig,
                        String vpcId, String securityGroupId) {
}
