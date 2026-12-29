package io.floci.aws.services.memorydb.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record SubnetGroup(String name, String description, String vpcId, List<Member> subnets, String arn,
                          Map<String, String> tags) {

    /** A subnet of the group, with its Availability Zone when the group took it. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Member(String identifier, String availabilityZone) {
    }

    public SubnetGroup {
        subnets = subnets == null ? List.of() : List.copyOf(subnets);
        tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }

    /** Reads a stored group: an earlier Floci kept the subnets as a map from each to its Availability Zone. */
    @JsonCreator
    static SubnetGroup stored(@JsonProperty("name") String name, @JsonProperty("description") String description,
                              @JsonProperty("vpcId") String vpcId, @JsonProperty("subnets") List<Member> subnets,
                              @JsonProperty("subnetAvailabilityZones") Map<String, String> earlier,
                              @JsonProperty("arn") String arn, @JsonProperty("tags") Map<String, String> tags) {
        return new SubnetGroup(name, description, vpcId, subnets != null || earlier == null ? subnets
                : earlier.entrySet().stream().map(zone -> new Member(zone.getKey(), zone.getValue())).toList(),
                arn, tags);
    }

    public SubnetGroup withTags(Map<String, String> changed) {
        return new SubnetGroup(name, description, vpcId, subnets, arn, changed);
    }
}
