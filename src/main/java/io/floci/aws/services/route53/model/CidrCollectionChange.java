package io.floci.aws.services.route53.model;

import java.util.List;

/**
 * What a request does to one location of a CIDR collection.
 *
 * @param puts whether it puts the CIDR blocks into the location, or takes away those the location has
 */
public record CidrCollectionChange(String location, boolean puts, List<String> blocks) {
}
