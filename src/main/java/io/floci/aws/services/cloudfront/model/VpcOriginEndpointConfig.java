package io.floci.aws.services.cloudfront.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * Where a VPC origin leads: {@code arn} is that of a load balancer or an EC2 instance, reached on {@code httpPort} or
 * {@code httpsPort} as {@code originProtocolPolicy} says.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VpcOriginEndpointConfig(String name, String arn, Integer httpPort, Integer httpsPort,
                                      String originProtocolPolicy, List<String> originSslProtocols,
                                      String ipAddressType) {
}
