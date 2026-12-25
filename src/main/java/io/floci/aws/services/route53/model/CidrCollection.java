package io.floci.aws.services.route53.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A CIDR collection of IP-based routing.
 *
 * @param version what every change of the collection counts up
 * @param blocks  the name of the location that each CIDR block belongs to
 */
@RegisterForReflection
public record CidrCollection(String id, String name, String callerReference, long version, Map<String, String> blocks) {
}
