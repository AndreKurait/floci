package io.floci.aws.services.ec2.model;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** One placement group, immutable: a change of its tags stores another record of the same generation. */
@RegisterForReflection
public record Ec2PlacementGroup(String accountId, String region, String partition, String groupName,
                                String groupId, String generation, String strategy, Integer partitionCount,
                                String spreadLevel, Map<String, String> tags) {

    public Ec2PlacementGroup {
        tags = Map.copyOf(tags);
    }

    public Ec2PlacementGroup withTags(Map<String, String> tags) {
        return new Ec2PlacementGroup(accountId, region, partition, groupName, groupId, generation, strategy,
                partitionCount, spreadLevel, tags);
    }

    public String arn() {
        return new AwsArnUtils.Arn(partition, "ec2", region, accountId, Ec2ResourceType.PLACEMENT_GROUP.prefix() + groupName).toString();
    }
}
