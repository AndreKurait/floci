package io.floci.aws.services.msk;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;

import java.util.List;

/**
 * What MSK's IAM access control asks of a role that reads a topic as a member of a consumer group: the "Consume
 * data" case of the Developer Guide's "Common use cases for client authorization policy".
 */
public final class KafkaReadPermissions {

    private KafkaReadPermissions() {
    }

    /** The permissions to read {@code topic} of the cluster as a member of {@code group}. */
    public static List<Permission> of(AwsArnUtils.Arn cluster, String topic, String group) {
        // cluster/<name>/<uuid>, whose topics and groups are topic/<name>/<uuid>/<topic> and group/...
        String clusterPath = cluster.resource().substring(cluster.resource().indexOf('/') + 1);
        String topicArn = AwsArnUtils.Arn.of("kafka", cluster.region(), cluster.accountId(),
                MskResourceType.TOPIC.prefix() + clusterPath + "/" + topic).toString();
        String groupArn = AwsArnUtils.Arn.of("kafka", cluster.region(), cluster.accountId(),
                MskResourceType.GROUP.prefix() + clusterPath + "/" + group).toString();
        return List.of(new Permission("kafka-cluster:Connect", cluster.toString()),
                new Permission("kafka-cluster:DescribeTopic", topicArn),
                new Permission("kafka-cluster:ReadData", topicArn),
                new Permission("kafka-cluster:AlterGroup", groupArn),
                new Permission("kafka-cluster:DescribeGroup", groupArn));
    }
}
