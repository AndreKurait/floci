package io.floci.aws.services.msk.iam;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Decides what of an IAM client's request reaches the broker, which itself checks nobody. Each request is checked as
 * Kafka's own authorizer checks it, with the {@code kafka-cluster} action the MSK developer guide gives for the Kafka
 * ACL. What the client may not do is taken out of the request, and answered with Kafka's own error for it, so a
 * client reports the topic, group or transactional ID it may not use as it does on MSK.
 *
 * <p>The broker's addresses are replaced in the responses that carry them: a client comes back to the name and port
 * this gate is in front of, never to a listener of the broker's own.
 */
final class KafkaRequestGate {

    static final short TRANSACTIONAL_ID_REFUSED = 53;
    static final short TOPIC_REFUSED = 29;
    static final short GROUP_REFUSED = 30;
    static final short CLUSTER_REFUSED = 31;
    private static final short INVALID_REQUEST = 42;
    private static final short OPERATION_NOT_ATTEMPTED = 55;
    private static final short FETCH_SESSION_ID_NOT_FOUND = 70;

    private static final int NO_SESSION = 0;
    /** Kafka's epoch of a fetch outside any session. */
    private static final int SESSIONLESS_EPOCH = -1;
    /** The replica ID of a consumer; any other would read as a broker does. */
    private static final int CONSUMER = -1;
    /** What Kafka reports for operations it was not asked to list. */
    private static final int OPERATIONS_NOT_LISTED = Integer.MIN_VALUE;
    private static final byte COORDINATES_GROUP = 0;
    private static final byte COORDINATES_TRANSACTION = 1;
    private static final byte TOPIC_CONFIGURATION = 2;
    private static final byte BROKER_CONFIGURATION = 4;
    /** Where a batch of records has its length, which counts what follows it, and its attributes. */
    private static final int BATCH_LENGTH = 8;
    private static final int BATCH_ATTRIBUTES = 21;
    private static final short IN_TRANSACTION = 0x10;
    private static final String REFUSED_MESSAGE = "Authorization failed.";

    /** Whether the signed-in caller has {@code permission} on the topic, group or transactional ID {@code name}. */
    interface Permissions {
        boolean allows(KafkaPermission permission, String name);

        /** As {@link #allows(KafkaPermission, String)}, on the cluster. */
        default boolean allows(KafkaPermission permission) {
            return allows(permission, null);
        }
    }

    /** What becomes of a request. */
    sealed interface Decision permits Forward, Answer, Close {
    }

    /**
     * The broker gets {@code request}, and the client the broker's response after {@code edit}, which is null where it
     * goes back as it is; {@code answered} is false for the one request a broker sends no response to.
     */
    record Forward(Map<String, Object> request, UnaryOperator<Map<String, Object>> edit, boolean answered)
            implements Decision {
    }

    /** The client gets {@code response}, and the broker nothing. */
    record Answer(Map<String, Object> response) implements Decision {
    }

    /** The connection ends, as Kafka ends one whose refused request takes no response. */
    record Close(String reason) implements Decision {
    }

    private final Permissions permissions;
    private final String advertisedHost;
    private final int advertisedPort;

    /**
     * @param permissions    the caller's
     * @param advertisedHost the broker's name, which a client connects to for every broker the responses name
     * @param advertisedPort the port there
     */
    KafkaRequestGate(Permissions permissions, String advertisedHost, int advertisedPort) {
        this.permissions = permissions;
        this.advertisedHost = advertisedHost;
        this.advertisedPort = advertisedPort;
    }

    Decision decide(KafkaApi api, int version, Map<String, Object> request) {
        return switch (api) {
            case PRODUCE -> produce(request);
            case FETCH -> fetch(version, request);
            case LIST_OFFSETS -> {
                request.put("ReplicaId", CONSUMER);
                yield topics(request, "Topics", "Name", KafkaPermission.DESCRIBE_TOPIC, "Topics",
                        partitions("Partitions", "PartitionIndex", "Partitions", Map.of("Timestamp", -1L,
                                "Offset", -1L, "LeaderEpoch", -1)));
            }
            case METADATA -> metadata(request);
            case OFFSET_COMMIT -> offsetCommit(request);
            case OFFSET_FETCH -> offsetFetch(request);
            case FIND_COORDINATOR -> findCoordinator(request);
            case JOIN_GROUP -> group(request, KafkaPermission.ALTER_GROUP, Map.of("GenerationId", -1,
                    "MemberId", request.get("MemberId")));
            case HEARTBEAT, LEAVE_GROUP, SYNC_GROUP -> group(request, KafkaPermission.ALTER_GROUP, Map.of());
            case DESCRIBE_GROUPS -> {
                request.put("IncludeAuthorizedOperations", false);
                yield groups(request, "Groups", KafkaPermission.DESCRIBE_GROUP, "Groups");
            }
            case LIST_GROUPS -> listGroups(request);
            case CREATE_TOPICS -> topics(request, "Topics", "Name", KafkaPermission.CREATE_TOPIC, "Topics",
                    KafkaRequestGate::refusedTopic);
            case DELETE_TOPICS -> names(request, "TopicNames", KafkaPermission.DELETE_TOPIC, "Responses",
                    name -> refusedTopic(Map.of("Name", name)));
            case DELETE_RECORDS -> topics(request, "Topics", "Name", KafkaPermission.DELETE_TOPIC, "Topics",
                    partitions("Partitions", "PartitionIndex", "Partitions", Map.of("LowWatermark", -1L)));
            case INIT_PRODUCER_ID -> initProducerId(request);
            case OFFSET_FOR_LEADER_EPOCH -> {
                request.put("ReplicaId", CONSUMER);
                yield topics(request, "Topics", "Topic", KafkaPermission.DESCRIBE_TOPIC, "Topics",
                        partitions("Partitions", "Partition", "Partitions", Map.of("LeaderEpoch", -1,
                                "EndOffset", -1L)));
            }
            case ADD_PARTITIONS_TO_TXN -> addPartitionsToTransaction(request);
            case ADD_OFFSETS_TO_TXN -> !permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID,
                    text(request, "TransactionalId")) ? error(TRANSACTIONAL_ID_REFUSED)
                    : group(request, KafkaPermission.ALTER_GROUP, Map.of());
            case END_TXN -> permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID,
                    text(request, "TransactionalId")) ? forward(request) : error(TRANSACTIONAL_ID_REFUSED);
            case TXN_OFFSET_COMMIT -> transactionalOffsetCommit(request);
            case DESCRIBE_CONFIGS -> configurations(request, KafkaPermission.DESCRIBE_TOPIC_CONFIGURATION,
                    KafkaPermission.DESCRIBE_CLUSTER_CONFIGURATION, "Results");
            case ALTER_CONFIGS, INCREMENTAL_ALTER_CONFIGS -> configurations(request,
                    KafkaPermission.ALTER_TOPIC_CONFIGURATION, KafkaPermission.ALTER_CLUSTER_CONFIGURATION,
                    "Responses");
            case CREATE_PARTITIONS -> topics(request, "Topics", "Name", KafkaPermission.ALTER_TOPIC, "Results",
                    KafkaRequestGate::refusedTopic);
            case DELETE_GROUPS -> groups(request, "GroupsNames", KafkaPermission.DELETE_GROUP, "Results");
        };
    }

    private Decision produce(Map<String, Object> request) {
        boolean answered = ((Short) request.get("Acks")) != 0;
        String transactionalId = text(request, "TransactionalId");
        boolean transactionRefused = transactionalId != null
                ? !permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID, transactionalId)
                : entries(request, "TopicData").stream().flatMap(topic -> entries(topic, "PartitionData").stream())
                        .anyMatch(partition -> inTransaction((ByteBuffer) partition.get("Records")));
        Function<Map<String, Object>, Map<String, Object>> refusal = partitions("PartitionData", "Index",
                "PartitionResponses", Map.of("BaseOffset", -1L, "LogAppendTimeMs", -1L, "LogStartOffset", -1L),
                "Index", transactionRefused ? TRANSACTIONAL_ID_REFUSED : TOPIC_REFUSED);
        Decision decision = transactionRefused ? refuseAll(request, "TopicData", "Responses", refusal)
                : split(request, "TopicData", topic -> permissions.allows(KafkaPermission.WRITE_DATA,
                        text(topic, "Name")), "Responses", refusal);
        if (answered) {
            return decision;
        }
        // Without an acknowledgement there is nothing to put a refusal in.
        return decision instanceof Forward whole && whole.edit() == null
                ? new Forward(whole.request(), null, false)
                : new Close("it may not write to a topic it asked no acknowledgement for");
    }

    /** Whether a batch of {@code records} says it is part of a transaction, which the broker reads from the batch. */
    private static boolean inTransaction(ByteBuffer records) {
        int at = 0;
        while (records != null && at < records.limit()) {
            int size = records.limit() - at < BATCH_ATTRIBUTES + 2 ? -1 : records.getInt(at + BATCH_LENGTH);
            if (size < BATCH_ATTRIBUTES || size > records.limit() - at - BATCH_LENGTH - 4) {
                throw new KafkaSchema.MalformedMessageException("a batch of records does not fit");
            }
            if ((records.getShort(at + BATCH_ATTRIBUTES) & IN_TRANSACTION) != 0) {
                return true;
            }
            at += BATCH_LENGTH + 4 + size;
        }
        return false;
    }

    /**
     * A fetch names every topic it reads: a session, whose later requests name only what changed, is never opened, so
     * no topic is read that was not checked for that very request. Kafka's clients take that answer from any broker.
     */
    private Decision fetch(int version, Map<String, Object> request) {
        Object session = request.get("SessionId");
        if (session != null && (Integer) session != NO_SESSION) {
            return error(FETCH_SESSION_ID_NOT_FOUND);
        }
        request.put("ReplicaId", CONSUMER);
        request.put("SessionId", NO_SESSION);
        request.put("SessionEpoch", SESSIONLESS_EPOCH);
        request.put("ForgottenTopicsData", List.of());
        Map<String, Object> refused = new HashMap<>(Map.of("HighWatermark", -1L, "LastStableOffset", -1L,
                "LogStartOffset", -1L, "PreferredReadReplica", -1, "Records", ByteBuffer.allocate(0)));
        return topics(request, "Topics", "Topic", KafkaPermission.READ_DATA, "Responses",
                partitions("Partitions", "Partition", "Partitions", refused, "PartitionIndex", TOPIC_REFUSED));
    }

    private Decision metadata(Map<String, Object> request) {
        request.put("IncludeClusterAuthorizedOperations", false);
        request.put("IncludeTopicAuthorizedOperations", false);
        List<Map<String, Object>> named = entries(request, "Topics");
        if (named == null) {
            request.put("AllowAutoTopicCreation", false);
            return new Forward(request, response -> {
                readdress(response);
                keep(response, "Topics", topic -> permissions.allows(KafkaPermission.DESCRIBE_TOPIC,
                        text(topic, "Name")));
                return response;
            }, true);
        }
        List<Map<String, Object>> described = new ArrayList<>();
        List<Map<String, Object>> refused = new ArrayList<>();
        boolean mayCreate = Boolean.TRUE.equals(request.get("AllowAutoTopicCreation"));
        for (Map<String, Object> topic : named) {
            String name = text(topic, "Name");
            if (permissions.allows(KafkaPermission.DESCRIBE_TOPIC, name)) {
                described.add(topic);
                mayCreate = mayCreate && permissions.allows(KafkaPermission.CREATE_TOPIC, name);
            } else {
                refused.add(new HashMap<>(Map.of("ErrorCode", TOPIC_REFUSED, "Name", name,
                        "TopicAuthorizedOperations", OPERATIONS_NOT_LISTED)));
            }
        }
        // A request without a topic left still reaches the broker: its response also says which brokers there are.
        request.put("Topics", described);
        request.put("AllowAutoTopicCreation", mayCreate);
        return new Forward(request, response -> {
            readdress(response);
            entries(response, "Topics").addAll(refused);
            return response;
        }, true);
    }

    private void readdress(Map<String, Object> response) {
        for (Map<String, Object> broker : entries(response, "Brokers")) {
            broker.put("Host", advertisedHost);
            broker.put("Port", advertisedPort);
        }
    }

    private Decision findCoordinator(Map<String, Object> request) {
        // Version 0 asks for a group's coordinator only.
        byte type = request.get("KeyType") == null ? COORDINATES_GROUP : (Byte) request.get("KeyType");
        String key = text(request, "Key");
        short refusal;
        if (type == COORDINATES_GROUP) {
            refusal = permissions.allows(KafkaPermission.DESCRIBE_GROUP, key) ? 0 : GROUP_REFUSED;
        } else if (type == COORDINATES_TRANSACTION) {
            refusal = permissions.allows(KafkaPermission.DESCRIBE_TRANSACTIONAL_ID, key) ? 0
                    : TRANSACTIONAL_ID_REFUSED;
        } else {
            refusal = INVALID_REQUEST;
        }
        if (refusal != 0) {
            return error(refusal, Map.of("NodeId", -1, "Port", -1));
        }
        return new Forward(request, response -> {
            if ((Short) response.get("ErrorCode") == 0) {
                response.put("Host", advertisedHost);
                response.put("Port", advertisedPort);
            }
            return response;
        }, true);
    }

    private Decision offsetCommit(Map<String, Object> request) {
        return offsets(request,
                permissions.allows(KafkaPermission.ALTER_GROUP, text(request, "GroupId")) ? 0 : GROUP_REFUSED);
    }

    private Decision transactionalOffsetCommit(Map<String, Object> request) {
        return permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID, text(request, "TransactionalId"))
                ? offsetCommit(request) : offsets(request, TRANSACTIONAL_ID_REFUSED);
    }

    /** Offsets to commit, all of them refused with {@code refusal} unless that is 0. */
    private Decision offsets(Map<String, Object> request, short refusal) {
        Function<Map<String, Object>, Map<String, Object>> refused = partitions("Partitions", "PartitionIndex",
                "Partitions", Map.of(), "PartitionIndex", refusal == 0 ? TOPIC_REFUSED : refusal);
        return refusal != 0 ? refuseAll(request, "Topics", "Topics", refused)
                : split(request, "Topics", topic -> permissions.allows(KafkaPermission.READ_DATA,
                        text(topic, "Name")), "Topics", refused);
    }

    private Decision offsetFetch(Map<String, Object> request) {
        if (!permissions.allows(KafkaPermission.DESCRIBE_GROUP, text(request, "GroupId"))) {
            return error(GROUP_REFUSED);
        }
        if (request.get("Topics") == null) {
            return new Forward(request, response -> {
                keep(response, "Topics", topic -> permissions.allows(KafkaPermission.DESCRIBE_TOPIC,
                        text(topic, "Name")));
                return response;
            }, true);
        }
        return topics(request, "Topics", "Name", KafkaPermission.DESCRIBE_TOPIC, "Topics", topic -> {
            List<Map<String, Object>> partitions = new ArrayList<>();
            for (Object partition : (List<?>) topic.get("PartitionIndexes")) {
                partitions.add(Map.of("PartitionIndex", partition, "CommittedOffset", -1L,
                        "CommittedLeaderEpoch", -1, "Metadata", "", "ErrorCode", TOPIC_REFUSED));
            }
            return Map.of("Name", topic.get("Name"), "Partitions", partitions);
        });
    }

    /** All of the cluster's groups for a caller that may describe the cluster, and otherwise those it may describe. */
    private Decision listGroups(Map<String, Object> request) {
        if (permissions.allows(KafkaPermission.DESCRIBE_CLUSTER)) {
            return forward(request);
        }
        return new Forward(request, response -> {
            keep(response, "Groups", group -> permissions.allows(KafkaPermission.DESCRIBE_GROUP,
                    text(group, "GroupId")));
            return response;
        }, true);
    }

    private Decision initProducerId(Map<String, Object> request) {
        String transactionalId = text(request, "TransactionalId");
        Map<String, Object> noProducer = Map.of("ProducerId", -1L, "ProducerEpoch", (short) -1);
        if (transactionalId != null) {
            return permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID, transactionalId) ? forward(request)
                    : error(TRANSACTIONAL_ID_REFUSED, noProducer);
        }
        return permissions.allows(KafkaPermission.WRITE_DATA_IDEMPOTENTLY) ? forward(request)
                : error(CLUSTER_REFUSED, noProducer);
    }

    /** All or nothing, as Kafka does it: a topic that is refused keeps the others out of the transaction too. */
    private Decision addPartitionsToTransaction(Map<String, Object> request) {
        boolean transactionAllowed = permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID,
                text(request, "V3AndBelowTransactionalId"));
        List<Map<String, Object>> results = new ArrayList<>();
        boolean refused = !transactionAllowed;
        for (Map<String, Object> topic : entries(request, "V3AndBelowTopics")) {
            boolean allowed = transactionAllowed && permissions.allows(KafkaPermission.WRITE_DATA, text(topic, "Name"));
            refused = refused || !allowed;
            short error = !transactionAllowed ? TRANSACTIONAL_ID_REFUSED
                    : allowed ? OPERATION_NOT_ATTEMPTED : TOPIC_REFUSED;
            List<Map<String, Object>> partitions = new ArrayList<>();
            for (Object partition : (List<?>) topic.get("Partitions")) {
                partitions.add(Map.of("PartitionIndex", partition, "PartitionErrorCode", error));
            }
            results.add(Map.of("Name", topic.get("Name"), "ResultsByPartition", partitions));
        }
        return refused ? new Answer(Map.of("ResultsByTopicV3AndBelow", results)) : forward(request);
    }

    private Decision configurations(Map<String, Object> request, KafkaPermission onTopic, KafkaPermission onCluster,
                                    String results) {
        Predicate<Map<String, Object>> allowed = resource -> switch ((Byte) resource.get("ResourceType")) {
            case TOPIC_CONFIGURATION -> permissions.allows(onTopic, text(resource, "ResourceName"));
            case BROKER_CONFIGURATION -> permissions.allows(onCluster);
            default -> false;
        };
        return split(request, "Resources", allowed, results, resource -> {
            byte type = (Byte) resource.get("ResourceType");
            short error = switch (type) {
                case TOPIC_CONFIGURATION -> TOPIC_REFUSED;
                case BROKER_CONFIGURATION -> CLUSTER_REFUSED;
                default -> INVALID_REQUEST;
            };
            String message = error == INVALID_REQUEST
                    ? "Floci serves IAM clients the configuration of topics and brokers only." : REFUSED_MESSAGE;
            return Map.of("ErrorCode", error, "ErrorMessage", message, "ResourceType", type,
                    "ResourceName", resource.get("ResourceName"));
        });
    }

    /** A request about one group, whose refusal is the response's error with {@code others} beside it. */
    private Decision group(Map<String, Object> request, KafkaPermission permission, Map<String, Object> others) {
        return permissions.allows(permission, text(request, "GroupId")) ? forward(request)
                : error(GROUP_REFUSED, others);
    }

    private Decision groups(Map<String, Object> request, String list, KafkaPermission permission, String results) {
        return names(request, list, permission, results, group -> Map.of("GroupId", group, "ErrorCode", GROUP_REFUSED,
                "AuthorizedOperations", OPERATIONS_NOT_LISTED));
    }

    private Decision topics(Map<String, Object> request, String list, String name, KafkaPermission permission,
                            String results, Function<Map<String, Object>, Map<String, Object>> refusal) {
        return split(request, list, topic -> permissions.allows(permission, text(topic, name)), results, refusal);
    }

    private Decision names(Map<String, Object> request, String list, KafkaPermission permission, String results,
                           Function<String, Map<String, Object>> refusal) {
        return split(request, list, name -> permissions.allows(permission, (String) name), results,
                name -> refusal.apply((String) name));
    }

    /**
     * Leaves in the request's {@code list} the entries {@code allowed}, and answers the others with {@code refusal} in
     * the response's {@code results}. A request with nothing left is not sent.
     */
    @SuppressWarnings("unchecked")
    private static <T> Decision split(Map<String, Object> request, String list, Predicate<T> allowed, String results,
                                      Function<T, Map<String, Object>> refusal) {
        List<T> sent = new ArrayList<>();
        List<Object> refused = new ArrayList<>();
        for (T entry : (List<T>) request.get(list)) {
            if (allowed.test(entry)) {
                sent.add(entry);
            } else {
                refused.add(refusal.apply(entry));
            }
        }
        if (refused.isEmpty()) {
            return forward(request);
        }
        if (sent.isEmpty()) {
            return new Answer(Map.of(results, refused));
        }
        request.put(list, sent);
        return new Forward(request, response -> {
            ((List<Object>) response.get(results)).addAll(refused);
            return response;
        }, true);
    }

    /**
     * Refuses every entry of {@code list} for what the whole request needs. Nothing is sent when it has no entries
     * either: a broker may act on the group or transactional ID alone, as Redpanda does, which makes the group.
     */
    private static Decision refuseAll(Map<String, Object> request, String list, String results,
                                      Function<Map<String, Object>, Map<String, Object>> refusal) {
        return new Answer(Map.of(results, entries(request, list).stream().map(refusal).toList()));
    }

    private static Function<Map<String, Object>, Map<String, Object>> partitions(
            String partitions, String index, String results, Map<String, Object> values) {
        return partitions(partitions, index, results, values, index, TOPIC_REFUSED);
    }

    /** A refused topic, under its own name, with {@code error} and {@code values} for each partition asked for. */
    private static Function<Map<String, Object>, Map<String, Object>> partitions(
            String partitions, String index, String results, Map<String, Object> values, String resultIndex,
            short error) {
        return topic -> {
            List<Map<String, Object>> refused = new ArrayList<>();
            for (Map<String, Object> partition : entries(topic, partitions)) {
                Map<String, Object> result = new HashMap<>(values);
                result.put(resultIndex, partition.get(index));
                result.put("ErrorCode", error);
                refused.add(result);
            }
            Map<String, Object> result = new LinkedHashMap<>();
            String name = topic.containsKey("Topic") ? "Topic" : "Name";
            result.put(name, topic.get(name));
            result.put(results, refused);
            return result;
        };
    }

    private static Map<String, Object> refusedTopic(Map<String, Object> topic) {
        return Map.of("Name", topic.get("Name"), "ErrorCode", TOPIC_REFUSED, "ErrorMessage", REFUSED_MESSAGE);
    }

    private static Decision forward(Map<String, Object> request) {
        return new Forward(request, null, true);
    }

    private static Decision error(short error) {
        return error(error, Map.of());
    }

    private static Decision error(short error, Map<String, Object> others) {
        Map<String, Object> response = new HashMap<>(others);
        response.put("ErrorCode", error);
        return new Answer(response);
    }

    private static void keep(Map<String, Object> response, String list, Predicate<Map<String, Object>> allowed) {
        entries(response, list).removeIf(allowed.negate());
    }

    private static String text(Map<String, Object> structure, String field) {
        return (String) structure.get(field);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> structure, String field) {
        return (List<Map<String, Object>>) structure.get(field);
    }
}
