package io.floci.aws.services.route53.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A CIDR collection: its locations by name, held as the location each block belongs to.
 *
 * @param arn null in a collection stored before it was kept here, together with the map's former name
 */
@RegisterForReflection
public record CidrCollection(String id, String arn, String name, String callerReference, long version,
                             @JsonAlias("blocks") Map<String, String> locationsByBlock) {

    public CidrCollection {
        locationsByBlock = Map.copyOf(locationsByBlock);
    }

    public CidrCollection withBlocks(Map<String, String> blocks) {
        return new CidrCollection(id, arn, name, callerReference, version + 1, blocks);
    }
}
