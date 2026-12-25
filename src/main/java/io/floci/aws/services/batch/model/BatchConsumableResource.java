package io.floci.aws.services.batch.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * What jobs need beside their compute environment, such as the tokens of a license.
 *
 * @param totalQuantity the total that was asked for: while jobs use more than that, the resource has what they use
 * @param inUseQuantity what the jobs that have started, and not ended, use
 * @param updates       when each update with a client token was made, by the token and what it asked for
 */
@RegisterForReflection
public record BatchConsumableResource(String name, String arn, String region, String resourceType, long totalQuantity,
                                      long inUseQuantity, long createdAt, Map<String, String> tags,
                                      Map<String, Long> updates) {

    public BatchConsumableResource withQuantities(long total, long inUse) {
        return new BatchConsumableResource(name, arn, region, resourceType, total, inUse, createdAt, tags, updates);
    }

    public BatchConsumableResource withTags(Map<String, String> tags) {
        return new BatchConsumableResource(name, arn, region, resourceType, totalQuantity, inUseQuantity, createdAt,
                tags, updates);
    }

    public BatchConsumableResource withUpdates(Map<String, Long> updates) {
        return new BatchConsumableResource(name, arn, region, resourceType, totalQuantity, inUseQuantity, createdAt,
                tags, updates);
    }
}
