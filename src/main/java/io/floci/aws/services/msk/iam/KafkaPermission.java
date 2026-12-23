package io.floci.aws.services.msk.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.msk.MskResourceType;

/**
 * The actions of MSK's IAM access control, each with the kind of resource it is granted on, as the table of the MSK
 * developer guide has them (https://docs.aws.amazon.com/msk/latest/developerguide/kafka-actions.html).
 */
enum KafkaPermission {

    CONNECT("Connect", MskResourceType.CLUSTER),
    DESCRIBE_CLUSTER("DescribeCluster", MskResourceType.CLUSTER),
    DESCRIBE_CLUSTER_CONFIGURATION("DescribeClusterDynamicConfiguration", MskResourceType.CLUSTER),
    ALTER_CLUSTER_CONFIGURATION("AlterClusterDynamicConfiguration", MskResourceType.CLUSTER),
    WRITE_DATA_IDEMPOTENTLY("WriteDataIdempotently", MskResourceType.CLUSTER),
    CREATE_TOPIC("CreateTopic", MskResourceType.TOPIC),
    DESCRIBE_TOPIC("DescribeTopic", MskResourceType.TOPIC),
    ALTER_TOPIC("AlterTopic", MskResourceType.TOPIC),
    DELETE_TOPIC("DeleteTopic", MskResourceType.TOPIC),
    DESCRIBE_TOPIC_CONFIGURATION("DescribeTopicDynamicConfiguration", MskResourceType.TOPIC),
    ALTER_TOPIC_CONFIGURATION("AlterTopicDynamicConfiguration", MskResourceType.TOPIC),
    READ_DATA("ReadData", MskResourceType.TOPIC),
    WRITE_DATA("WriteData", MskResourceType.TOPIC),
    DESCRIBE_GROUP("DescribeGroup", MskResourceType.GROUP),
    ALTER_GROUP("AlterGroup", MskResourceType.GROUP),
    DELETE_GROUP("DeleteGroup", MskResourceType.GROUP),
    DESCRIBE_TRANSACTIONAL_ID("DescribeTransactionalId", MskResourceType.TRANSACTIONAL_ID),
    ALTER_TRANSACTIONAL_ID("AlterTransactionalId", MskResourceType.TRANSACTIONAL_ID);

    private final String action;
    private final MskResourceType type;

    KafkaPermission(String action, MskResourceType type) {
        this.action = "kafka-cluster:" + action;
        this.type = type;
    }

    String action() {
        return action;
    }

    /**
     * The ARN the action is checked on: the cluster's own, or that of its topic, group or transactional ID
     * {@code name}, which ends in the cluster's name and UUID and then the name.
     */
    String resource(AwsArnUtils.Arn cluster, String name) {
        if (type == MskResourceType.CLUSTER) {
            return cluster.toString();
        }
        String clusterPath = cluster.resource().substring(cluster.resource().indexOf('/') + 1);
        return AwsArnUtils.Arn.of("kafka", cluster.region(), cluster.accountId(),
                type.prefix() + clusterPath + "/" + name).toString();
    }
}
