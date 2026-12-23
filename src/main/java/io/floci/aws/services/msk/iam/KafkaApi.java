package io.floci.aws.services.msk.iam;

import java.util.Optional;

/**
 * The Kafka requests an IAM client may send, each with the versions Floci takes and what those carry. They are the
 * versions before Kafka's second, "flexible" encoding, which every client since Kafka 2.1 can still use, Kafka 4's
 * included: a client asks for the versions first and keeps to them. Fetch ends before topics go by ID. The fields
 * are those of Kafka's message definitions
 * (https://github.com/apache/kafka/tree/3.9/clients/src/main/resources/common/message).
 */
enum KafkaApi {

    PRODUCE(0, 3, 8,
            "TransactionalId:string? Acks:int16 TimeoutMs:int32 "
                    + "TopicData[ Name:string PartitionData[ Index:int32 Records:bytes? ] ]",
            "Responses[ Name:string PartitionResponses[ Index:int32 ErrorCode:int16 BaseOffset:int64 "
                    + "LogAppendTimeMs:int64 LogStartOffset@5+:int64 RecordErrors@8+[ BatchIndex:int32 "
                    + "BatchIndexErrorMessage:string? ] ErrorMessage@8+:string? ] ] ThrottleTimeMs:int32"),
    FETCH(1, 4, 11,
            "ReplicaId:int32 MaxWaitMs:int32 MinBytes:int32 MaxBytes:int32 IsolationLevel:int8 SessionId@7+:int32 "
                    + "SessionEpoch@7+:int32 Topics[ Topic:string Partitions[ Partition:int32 "
                    + "CurrentLeaderEpoch@9+:int32 FetchOffset:int64 LogStartOffset@5+:int64 "
                    + "PartitionMaxBytes:int32 ] ] ForgottenTopicsData@7+[ Topic:string Partitions:int32[] ] "
                    + "RackId@11+:string",
            "ThrottleTimeMs:int32 ErrorCode@7+:int16 SessionId@7+:int32 Responses[ Topic:string Partitions[ "
                    + "PartitionIndex:int32 ErrorCode:int16 HighWatermark:int64 LastStableOffset:int64 "
                    + "LogStartOffset@5+:int64 AbortedTransactions?[ ProducerId:int64 FirstOffset:int64 ] "
                    + "PreferredReadReplica@11+:int32 Records:bytes? ] ]"),
    LIST_OFFSETS(2, 1, 5,
            "ReplicaId:int32 IsolationLevel@2+:int8 Topics[ Name:string Partitions[ PartitionIndex:int32 "
                    + "CurrentLeaderEpoch@4+:int32 Timestamp:int64 ] ]",
            "ThrottleTimeMs@2+:int32 Topics[ Name:string Partitions[ PartitionIndex:int32 ErrorCode:int16 "
                    + "Timestamp:int64 Offset:int64 LeaderEpoch@4+:int32 ] ]"),
    // From version 4, the first whose request says whether a topic it names may be created.
    METADATA(3, 4, 8,
            "Topics?[ Name:string ] AllowAutoTopicCreation:bool IncludeClusterAuthorizedOperations@8+:bool "
                    + "IncludeTopicAuthorizedOperations@8+:bool",
            "ThrottleTimeMs:int32 Brokers[ NodeId:int32 Host:string Port:int32 Rack:string? ] ClusterId:string? "
                    + "ControllerId:int32 Topics[ ErrorCode:int16 Name:string IsInternal:bool Partitions[ "
                    + "ErrorCode:int16 PartitionIndex:int32 LeaderId:int32 LeaderEpoch@7+:int32 "
                    + "ReplicaNodes:int32[] IsrNodes:int32[] OfflineReplicas@5+:int32[] ] "
                    + "TopicAuthorizedOperations@8+:int32 ] ClusterAuthorizedOperations@8+:int32"),
    OFFSET_COMMIT(8, 2, 7,
            "GroupId:string GenerationIdOrMemberEpoch:int32 MemberId:string GroupInstanceId@7+:string? "
                    + "RetentionTimeMs@2-4:int64 Topics[ Name:string Partitions[ PartitionIndex:int32 "
                    + "CommittedOffset:int64 CommittedLeaderEpoch@6+:int32 CommittedMetadata:string? ] ]",
            "ThrottleTimeMs@3+:int32 Topics[ Name:string Partitions[ PartitionIndex:int32 ErrorCode:int16 ] ]"),
    OFFSET_FETCH(9, 2, 5,
            "GroupId:string Topics?[ Name:string PartitionIndexes:int32[] ]",
            "ThrottleTimeMs@3+:int32 Topics[ Name:string Partitions[ PartitionIndex:int32 CommittedOffset:int64 "
                    + "CommittedLeaderEpoch@5+:int32 Metadata:string? ErrorCode:int16 ] ] ErrorCode:int16"),
    FIND_COORDINATOR(10, 0, 2,
            "Key:string KeyType@1+:int8",
            "ThrottleTimeMs@1+:int32 ErrorCode:int16 ErrorMessage@1+:string? NodeId:int32 Host:string Port:int32"),
    JOIN_GROUP(11, 0, 5,
            "GroupId:string SessionTimeoutMs:int32 RebalanceTimeoutMs@1+:int32 MemberId:string "
                    + "GroupInstanceId@5+:string? ProtocolType:string Protocols[ Name:string Metadata:bytes ]",
            "ThrottleTimeMs@2+:int32 ErrorCode:int16 GenerationId:int32 ProtocolName:string Leader:string "
                    + "MemberId:string Members[ MemberId:string GroupInstanceId@5+:string? Metadata:bytes ]"),
    HEARTBEAT(12, 0, 3,
            "GroupId:string GenerationId:int32 MemberId:string GroupInstanceId@3+:string?",
            "ThrottleTimeMs@1+:int32 ErrorCode:int16"),
    LEAVE_GROUP(13, 0, 3,
            "GroupId:string MemberId@0-2:string Members@3+[ MemberId:string GroupInstanceId:string? ]",
            "ThrottleTimeMs@1+:int32 ErrorCode:int16 Members@3+[ MemberId:string GroupInstanceId:string? "
                    + "ErrorCode:int16 ]"),
    SYNC_GROUP(14, 0, 3,
            "GroupId:string GenerationId:int32 MemberId:string GroupInstanceId@3+:string? "
                    + "Assignments[ MemberId:string Assignment:bytes ]",
            "ThrottleTimeMs@1+:int32 ErrorCode:int16 Assignment:bytes"),
    DESCRIBE_GROUPS(15, 0, 4,
            "Groups:string[] IncludeAuthorizedOperations@3+:bool",
            "ThrottleTimeMs@1+:int32 Groups[ ErrorCode:int16 GroupId:string GroupState:string ProtocolType:string "
                    + "ProtocolData:string Members[ MemberId:string GroupInstanceId@4+:string? ClientId:string "
                    + "ClientHost:string MemberMetadata:bytes MemberAssignment:bytes ] "
                    + "AuthorizedOperations@3+:int32 ]"),
    LIST_GROUPS(16, 0, 2,
            "",
            "ThrottleTimeMs@1+:int32 ErrorCode:int16 Groups[ GroupId:string ProtocolType:string ]"),
    CREATE_TOPICS(19, 2, 4,
            "Topics[ Name:string NumPartitions:int32 ReplicationFactor:int16 Assignments[ PartitionIndex:int32 "
                    + "BrokerIds:int32[] ] Configs[ Name:string Value:string? ] ] timeoutMs:int32 "
                    + "validateOnly:bool",
            "ThrottleTimeMs:int32 Topics[ Name:string ErrorCode:int16 ErrorMessage:string? ]"),
    DELETE_TOPICS(20, 1, 3,
            "TopicNames:string[] TimeoutMs:int32",
            "ThrottleTimeMs:int32 Responses[ Name:string ErrorCode:int16 ]"),
    DELETE_RECORDS(21, 0, 1,
            "Topics[ Name:string Partitions[ PartitionIndex:int32 Offset:int64 ] ] TimeoutMs:int32",
            "ThrottleTimeMs:int32 Topics[ Name:string Partitions[ PartitionIndex:int32 LowWatermark:int64 "
                    + "ErrorCode:int16 ] ]"),
    INIT_PRODUCER_ID(22, 0, 1,
            "TransactionalId:string? TransactionTimeoutMs:int32",
            "ThrottleTimeMs:int32 ErrorCode:int16 ProducerId:int64 ProducerEpoch:int16"),
    OFFSET_FOR_LEADER_EPOCH(23, 2, 3,
            "ReplicaId@3+:int32 Topics[ Topic:string Partitions[ Partition:int32 CurrentLeaderEpoch:int32 "
                    + "LeaderEpoch:int32 ] ]",
            "ThrottleTimeMs:int32 Topics[ Topic:string Partitions[ ErrorCode:int16 Partition:int32 "
                    + "LeaderEpoch:int32 EndOffset:int64 ] ]"),
    ADD_PARTITIONS_TO_TXN(24, 0, 2,
            "V3AndBelowTransactionalId:string V3AndBelowProducerId:int64 V3AndBelowProducerEpoch:int16 "
                    + "V3AndBelowTopics[ Name:string Partitions:int32[] ]",
            "ThrottleTimeMs:int32 ResultsByTopicV3AndBelow[ Name:string ResultsByPartition[ PartitionIndex:int32 "
                    + "PartitionErrorCode:int16 ] ]"),
    ADD_OFFSETS_TO_TXN(25, 0, 2,
            "TransactionalId:string ProducerId:int64 ProducerEpoch:int16 GroupId:string",
            "ThrottleTimeMs:int32 ErrorCode:int16"),
    END_TXN(26, 0, 2,
            "TransactionalId:string ProducerId:int64 ProducerEpoch:int16 Committed:bool",
            "ThrottleTimeMs:int32 ErrorCode:int16"),
    TXN_OFFSET_COMMIT(28, 0, 2,
            "TransactionalId:string GroupId:string ProducerId:int64 ProducerEpoch:int16 Topics[ Name:string "
                    + "Partitions[ PartitionIndex:int32 CommittedOffset:int64 CommittedLeaderEpoch@2+:int32 "
                    + "CommittedMetadata:string? ] ]",
            "ThrottleTimeMs:int32 Topics[ Name:string Partitions[ PartitionIndex:int32 ErrorCode:int16 ] ]"),
    DESCRIBE_CONFIGS(32, 1, 3,
            "Resources[ ResourceType:int8 ResourceName:string ConfigurationKeys:string[]? ] IncludeSynonyms:bool "
                    + "IncludeDocumentation@3+:bool",
            "ThrottleTimeMs:int32 Results[ ErrorCode:int16 ErrorMessage:string? ResourceType:int8 "
                    + "ResourceName:string Configs[ Name:string Value:string? ReadOnly:bool ConfigSource:int8 "
                    + "IsSensitive:bool Synonyms[ Name:string Value:string? Source:int8 ] ConfigType@3+:int8 "
                    + "Documentation@3+:string? ] ]"),
    ALTER_CONFIGS(33, 0, 1,
            "Resources[ ResourceType:int8 ResourceName:string Configs[ Name:string Value:string? ] ] "
                    + "ValidateOnly:bool",
            "ThrottleTimeMs:int32 Responses[ ErrorCode:int16 ErrorMessage:string? ResourceType:int8 "
                    + "ResourceName:string ]"),
    CREATE_PARTITIONS(37, 0, 1,
            "Topics[ Name:string Count:int32 Assignments?[ BrokerIds:int32[] ] ] TimeoutMs:int32 ValidateOnly:bool",
            "ThrottleTimeMs:int32 Results[ Name:string ErrorCode:int16 ErrorMessage:string? ]"),
    DELETE_GROUPS(42, 0, 1,
            "GroupsNames:string[]",
            "ThrottleTimeMs:int32 Results[ GroupId:string ErrorCode:int16 ]"),
    INCREMENTAL_ALTER_CONFIGS(44, 0, 0,
            "Resources[ ResourceType:int8 ResourceName:string Configs[ Name:string ConfigOperation:int8 "
                    + "Value:string? ] ] ValidateOnly:bool",
            "ThrottleTimeMs:int32 Responses[ ErrorCode:int16 ErrorMessage:string? ResourceType:int8 "
                    + "ResourceName:string ]");

    private final int key;
    private final int oldest;
    private final int newest;
    private final KafkaSchema request;
    private final KafkaSchema response;

    KafkaApi(int key, int oldest, int newest, String request, String response) {
        this.key = key;
        this.oldest = oldest;
        this.newest = newest;
        this.request = KafkaSchema.of(request);
        this.response = KafkaSchema.of(response);
    }

    static Optional<KafkaApi> of(int key) {
        for (KafkaApi api : values()) {
            if (api.key == key) {
                return Optional.of(api);
            }
        }
        return Optional.empty();
    }

    int key() {
        return key;
    }

    int oldest() {
        return oldest;
    }

    int newest() {
        return newest;
    }

    boolean takes(int version) {
        return version >= oldest && version <= newest;
    }

    KafkaSchema request() {
        return request;
    }

    KafkaSchema response() {
        return response;
    }
}
