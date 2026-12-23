package io.floci.aws.services.msk.iam;

import io.floci.aws.services.msk.iam.KafkaRequestGate.Answer;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Close;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Decision;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Forward;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaRequestGateTest {

    private static final String BROKER = "b-1.orders.abc123.c1.kafka.us-east-1.amazonaws.com";
    /** A batch of one record, and one that is part of a transaction, as Apache Kafka 3.9 writes them. */
    private static final String BATCH = "000000000000000000000039ffffffff02e1b9f431000000000000000000000000000100000000"
            + "00000001ffffffffffffffffffffffffffff000000010e00000001027600";
    private static final String TRANSACTIONAL_BATCH = "000000000000000000000039ffffffff02f87309490010000000000000"
            + "00000000000100000000000000010000000000000005000100000000000000010e00000001027600";

    /** A request of each type about the topic, group and transactional ID given, with what Kafka checks it for. */
    private record Example(Map<String, Object> request, List<String> checks) {
    }

    // Catches: a request type that reaches the broker unchecked, or checked for an action other than AWS's table gives.
    @Test
    void eachRequestIsSentOnlyWithTheActionsAwsGivesForIt() {
        Map<KafkaApi, Example> examples = examples();
        assertEquals(Set.of(KafkaApi.values()), examples.keySet(), "every request type has an example");

        examples.forEach((api, example) -> {
            for (int version = api.oldest(); version <= api.newest(); version++) {
                String what = api + ", version " + version;
                Granted all = new Granted();
                assertInstanceOf(Forward.class, decide(all, api, version, example.request()), what);
                assertEquals(new TreeSet<>(example.checks()), all.asked, what);
                for (String check : example.checks()) {
                    Decision without = decide(new Granted(check), api, version, example.request());
                    assertFalse(without instanceof Forward forward && forward.edit() == null,
                            what + " is sent unchanged without " + check);
                }
            }
        });
    }

    // Catches: a request that lists no topic sent on for a group or transactional ID the caller may not use, for want
    // of a topic to answer the refusal for. The broker makes a group of any name it is sent that way.
    @Test
    void aRefusedGroupOrTransactionalIdIsNotSentWithoutATopicEither() {
        Map<KafkaApi, String> lists = Map.of(KafkaApi.PRODUCE, "TopicData", KafkaApi.OFFSET_COMMIT, "Topics",
                KafkaApi.TXN_OFFSET_COMMIT, "Topics", KafkaApi.ADD_PARTITIONS_TO_TXN, "V3AndBelowTopics");
        Map<KafkaApi, Example> examples = examples();

        lists.forEach((api, list) -> {
            Map<String, Object> request = new HashMap<>(examples.get(api).request());
            request.put(list, List.of());
            for (int version = api.oldest(); version <= api.newest(); version++) {
                String what = api + ", version " + version;
                Granted all = new Granted();
                assertInstanceOf(Forward.class, decide(all, api, version, request), what);
                assertFalse(all.asked.isEmpty(), what);
                for (String check : all.asked) {
                    Answer answer = assertInstanceOf(Answer.class, decide(new Granted(check), api, version, request),
                            what + " without " + check);
                    assertRoundTrip(api.response(), version, read(api.response(), version, answer.response()));
                }
            }
        });
        Map<String, Object> unacknowledged = Map.of("TransactionalId", "payments", "Acks", (short) 0);
        assertInstanceOf(Close.class, decide(new Granted("AlterTransactionalId payments"), KafkaApi.PRODUCE, 7,
                unacknowledged));
    }

    // Catches: a refused topic's request reaching the broker beside an allowed one, or its refusal left out of the
    // answer, which would leave a client waiting for it.
    @Test
    void whatIsRefusedIsTakenOutOfTheRequestAndAnsweredBesideTheBrokersAnswer() {
        Granted granted = new Granted("WriteData secret");
        Map<String, Object> request = Map.of("Acks", (short) -1, "TimeoutMs", 1000, "TopicData", List.of(
                produced("orders", BATCH), produced("secret", BATCH)));

        Forward forward = assertInstanceOf(Forward.class, decide(granted, KafkaApi.PRODUCE, 8, request));

        assertEquals(List.of("orders"), names(forward.request(), "TopicData", "Name"));
        assertTrue(forward.answered());
        Map<String, Object> response = forward.edit().apply(read(KafkaApi.PRODUCE.response(), 8, Map.of("Responses",
                List.of(Map.of("Name", "orders", "PartitionResponses", List.of(Map.of("BaseOffset", 7L)))))));
        assertEquals(List.of("orders", "secret"), names(response, "Responses", "Name"));
        Map<String, Object> refused = entries(entries(response, "Responses").get(1), "PartitionResponses").getFirst();
        assertEquals(KafkaRequestGate.TOPIC_REFUSED, refused.get("ErrorCode"));
        assertEquals(-1L, refused.get("BaseOffset"));
        assertRoundTrip(KafkaApi.PRODUCE.response(), 8, response);
    }

    // Catches: a producer that asked for no acknowledgement told nothing of its refusal, or answered, which would
    // shift every later answer of the connection.
    @Test
    void aRefusedWriteWithoutAcknowledgementEndsTheConnection() {
        Map<String, Object> request = Map.of("Acks", (short) 0, "TopicData", List.of(produced("orders", BATCH)));

        assertInstanceOf(Close.class, decide(new Granted("WriteData orders"), KafkaApi.PRODUCE, 7, request));
        Forward forward = assertInstanceOf(Forward.class,
                decide(new Granted(), KafkaApi.PRODUCE, 7, request));
        assertFalse(forward.answered(), "the broker answers none");
        assertNull(forward.edit());
    }

    // Catches: records written into a transaction by a client that names no transactional ID, so that is not asked
    // whether it may use one.
    @Test
    void recordsOfATransactionNeedATransactionalId() {
        Map<String, Object> unnamed = Map.of("Acks", (short) -1, "TopicData", List.of(produced("orders", BATCH),
                produced("refunds", BATCH + TRANSACTIONAL_BATCH)));

        Answer answer = assertInstanceOf(Answer.class, decide(new Granted(), KafkaApi.PRODUCE, 7, unnamed));

        for (Map<String, Object> topic : entries(answer.response(), "Responses")) {
            assertEquals(KafkaRequestGate.TRANSACTIONAL_ID_REFUSED,
                    entries(topic, "PartitionResponses").getFirst().get("ErrorCode"));
        }
        for (String malformed : List.of(BATCH.substring(0, 40), BATCH.substring(0, BATCH.length() - 2),
                BATCH.replace("00000039", "ffffffff"))) {
            assertThrows(KafkaSchema.MalformedMessageException.class, () -> decide(new Granted(),
                    KafkaApi.PRODUCE, 7, Map.of("Acks", (short) -1, "TopicData",
                            List.of(produced("orders", malformed)))), malformed);
        }
    }

    // Catches: a fetch session, whose later requests name only what changed, opened, so that topics are read that the
    // request at hand does not name.
    @Test
    void noFetchSessionIsOpened() {
        Map<String, Object> request = Map.of("ReplicaId", 2, "SessionId", 0, "SessionEpoch", 0,
                "Topics", List.of(fetched("orders")), "ForgottenTopicsData", List.of(Map.of("Topic", "old")));

        Forward forward = assertInstanceOf(Forward.class, decide(new Granted(), KafkaApi.FETCH, 11, request));

        assertEquals(-1, forward.request().get("ReplicaId"), "a consumer, not another broker");
        assertEquals(0, forward.request().get("SessionId"));
        assertEquals(-1, forward.request().get("SessionEpoch"));
        assertEquals(List.of(), forward.request().get("ForgottenTopicsData"));

        Answer answer = assertInstanceOf(Answer.class, decide(new Granted(), KafkaApi.FETCH, 11,
                Map.of("SessionId", 9, "SessionEpoch", 4)));
        assertEquals((short) 70, answer.response().get("ErrorCode"), "FETCH_SESSION_ID_NOT_FOUND");
    }

    // Catches: a client sent to a listener of the broker's own, which checks nobody, or told of topics it may not see.
    @Test
    void metadataNamesTheIamAddressAndOnlyTheTopicsTheCallerMaySee() {
        Map<String, Object> response = Map.of("Brokers", List.of(Map.of("NodeId", 1, "Host", "floci-aws-msk-x",
                "Port", 9092)), "Topics", List.of(Map.of("Name", "orders"), Map.of("Name", "secret")));
        Granted granted = new Granted("DescribeTopic secret");

        Forward every = assertInstanceOf(Forward.class, decide(granted, KafkaApi.METADATA, 8,
                Map.of("AllowAutoTopicCreation", true)));
        Map<String, Object> listed = every.edit().apply(read(KafkaApi.METADATA.response(), 8, response));

        assertNull(every.request().get("Topics"), "every topic is asked for");
        assertEquals(List.of("orders"), names(listed, "Topics", "Name"));
        assertEquals(List.of(BROKER), names(listed, "Brokers", "Host"));
        assertEquals(9098, entries(listed, "Brokers").getFirst().get("Port"));

        Forward named = assertInstanceOf(Forward.class, decide(granted, KafkaApi.METADATA, 8, Map.of("Topics",
                List.of(Map.of("Name", "orders"), Map.of("Name", "secret")), "AllowAutoTopicCreation", true)));
        assertEquals(List.of("orders"), names(named.request(), "Topics", "Name"));
        Map<String, Object> answered = named.edit().apply(read(KafkaApi.METADATA.response(), 8,
                Map.of("Topics", List.of(Map.of("Name", "orders")))));
        assertEquals(KafkaRequestGate.TOPIC_REFUSED, entries(answered, "Topics").get(1).get("ErrorCode"));
        assertRoundTrip(KafkaApi.METADATA.response(), 8, answered);

        Forward none = assertInstanceOf(Forward.class, decide(granted, KafkaApi.METADATA, 8,
                Map.of("Topics", List.of(Map.of("Name", "secret")))));
        assertEquals(List.of(), none.request().get("Topics"), "no topic, which null would make every topic");
    }

    // Catches: a topic made by asking for its metadata, by a caller that may not create it.
    @Test
    void aTopicIsCreatedByAskingForItOnlyWhereTheCallerMayCreateIt() {
        Map<String, Object> request = Map.of("Topics", List.of(Map.of("Name", "orders"), Map.of("Name", "new")),
                "AllowAutoTopicCreation", true);

        assertEquals(true, assertInstanceOf(Forward.class, decide(new Granted(), KafkaApi.METADATA, 4, request))
                .request().get("AllowAutoTopicCreation"));
        assertEquals(false, assertInstanceOf(Forward.class, decide(new Granted("CreateTopic new"),
                KafkaApi.METADATA, 4, request)).request().get("AllowAutoTopicCreation"));
    }

    // Catches: a coordinator's own address given to the client, or a kind of coordinator nothing is checked for.
    @Test
    void aCoordinatorIsFoundAtTheIamAddress() {
        Forward forward = assertInstanceOf(Forward.class, decide(new Granted(), KafkaApi.FIND_COORDINATOR, 2,
                Map.of("Key", "billing", "KeyType", (byte) 0)));

        Map<String, Object> found = forward.edit().apply(read(KafkaApi.FIND_COORDINATOR.response(), 2,
                Map.of("NodeId", 1, "Host", "floci-aws-msk-x", "Port", 9092)));
        assertEquals(BROKER, found.get("Host"));
        assertEquals(9098, found.get("Port"));

        Answer share = assertInstanceOf(Answer.class, decide(new Granted(), KafkaApi.FIND_COORDINATOR, 2,
                Map.of("Key", "billing", "KeyType", (byte) 2)));
        assertEquals((short) 42, share.response().get("ErrorCode"), "INVALID_REQUEST");
        Answer transaction = assertInstanceOf(Answer.class, decide(new Granted("DescribeTransactionalId payments"),
                KafkaApi.FIND_COORDINATOR, 1, Map.of("Key", "payments", "KeyType", (byte) 1)));
        assertEquals(KafkaRequestGate.TRANSACTIONAL_ID_REFUSED, transaction.response().get("ErrorCode"));
    }

    // Catches: every group of the cluster, or every topic a group read, listed to a caller that may see some.
    @Test
    void listsHoldOnlyWhatTheCallerMayDescribe() {
        Map<String, Object> groups = Map.of("Groups", List.of(Map.of("GroupId", "billing"),
                Map.of("GroupId", "audit")));
        Forward some = assertInstanceOf(Forward.class, decide(new Granted("DescribeCluster", "DescribeGroup audit"),
                KafkaApi.LIST_GROUPS, 2, Map.of()));
        assertEquals(List.of("billing"), names(some.edit().apply(read(KafkaApi.LIST_GROUPS.response(), 2, groups)),
                "Groups", "GroupId"));

        Forward offsets = assertInstanceOf(Forward.class, decide(new Granted("DescribeTopic secret"),
                KafkaApi.OFFSET_FETCH, 5, Map.of("GroupId", "billing")));
        assertEquals(List.of("orders"), names(offsets.edit().apply(read(KafkaApi.OFFSET_FETCH.response(), 5,
                Map.of("Topics", List.of(Map.of("Name", "orders"), Map.of("Name", "secret"))))), "Topics", "Name"));
    }

    // Catches: part of a transaction taken, where Kafka takes all of it or nothing.
    @Test
    void aTransactionWithARefusedTopicIsRefusedWhole() {
        Answer answer = assertInstanceOf(Answer.class, decide(new Granted("WriteData secret"),
                KafkaApi.ADD_PARTITIONS_TO_TXN, 1, Map.of("V3AndBelowTransactionalId", "payments",
                        "V3AndBelowTopics", List.of(Map.of("Name", "orders", "Partitions", List.of(0)),
                                Map.of("Name", "secret", "Partitions", List.of(0))))));

        List<Object> errors = entries(answer.response(), "ResultsByTopicV3AndBelow").stream()
                .map(topic -> entries(topic, "ResultsByPartition").getFirst().get("PartitionErrorCode")).toList();
        assertEquals(List.of((short) 55, KafkaRequestGate.TOPIC_REFUSED), errors,
                "OPERATION_NOT_ATTEMPTED, and the refused one");
    }

    // Catches: a configuration resource of another kind, such as a broker's loggers, passed on unchecked.
    @Test
    void onlyTopicsAndBrokersHaveAConfigurationToRead() {
        Forward forward = assertInstanceOf(Forward.class, decide(new Granted(), KafkaApi.DESCRIBE_CONFIGS, 2,
                Map.of("Resources", List.of(resource(2, "orders"), resource(8, "1"), resource(4, "1")))));

        assertEquals(List.of("orders", "1"), names(forward.request(), "Resources", "ResourceName"));
        assertEquals((byte) 4, entries(forward.request(), "Resources").get(1).get("ResourceType"));
    }

    private static Map<KafkaApi, Example> examples() {
        Map<String, Object> partition = Map.of("PartitionIndex", 0);
        Map<String, Object> topic = Map.of("Name", "orders", "Partitions", List.of(partition));
        Map<KafkaApi, Example> examples = new EnumMap<>(KafkaApi.class);
        examples.put(KafkaApi.PRODUCE, example(Map.of("TransactionalId", "payments", "Acks", (short) -1,
                "TopicData", List.of(produced("orders", BATCH))), "AlterTransactionalId payments",
                "WriteData orders"));
        examples.put(KafkaApi.FETCH, example(Map.of("Topics", List.of(fetched("orders"))), "ReadData orders"));
        examples.put(KafkaApi.LIST_OFFSETS, example(Map.of("Topics", List.of(topic)), "DescribeTopic orders"));
        examples.put(KafkaApi.METADATA, example(Map.of("Topics", List.of(Map.of("Name", "orders")),
                "AllowAutoTopicCreation", true), "CreateTopic orders", "DescribeTopic orders"));
        examples.put(KafkaApi.OFFSET_COMMIT, example(Map.of("GroupId", "billing", "Topics", List.of(topic)),
                "AlterGroup billing", "ReadData orders"));
        examples.put(KafkaApi.OFFSET_FETCH, example(Map.of("GroupId", "billing", "Topics", List.of(Map.of("Name",
                "orders", "PartitionIndexes", List.of(0)))), "DescribeGroup billing", "DescribeTopic orders"));
        examples.put(KafkaApi.FIND_COORDINATOR, example(Map.of("Key", "billing"), "DescribeGroup billing"));
        for (KafkaApi group : List.of(KafkaApi.JOIN_GROUP, KafkaApi.HEARTBEAT, KafkaApi.LEAVE_GROUP,
                KafkaApi.SYNC_GROUP)) {
            examples.put(group, example(Map.of("GroupId", "billing"), "AlterGroup billing"));
        }
        examples.put(KafkaApi.DESCRIBE_GROUPS, example(Map.of("Groups", List.of("billing")),
                "DescribeGroup billing"));
        examples.put(KafkaApi.LIST_GROUPS, example(Map.of(), "DescribeCluster"));
        examples.put(KafkaApi.CREATE_TOPICS, example(Map.of("Topics", List.of(Map.of("Name", "orders"))),
                "CreateTopic orders"));
        examples.put(KafkaApi.DELETE_TOPICS, example(Map.of("TopicNames", List.of("orders")),
                "DeleteTopic orders"));
        examples.put(KafkaApi.DELETE_RECORDS, example(Map.of("Topics", List.of(topic)), "DeleteTopic orders"));
        examples.put(KafkaApi.INIT_PRODUCER_ID, example(Map.of("TransactionalId", "payments"),
                "AlterTransactionalId payments"));
        examples.put(KafkaApi.OFFSET_FOR_LEADER_EPOCH, example(Map.of("Topics", List.of(Map.of("Topic", "orders",
                "Partitions", List.of(Map.of("Partition", 0))))), "DescribeTopic orders"));
        examples.put(KafkaApi.ADD_PARTITIONS_TO_TXN, example(Map.of("V3AndBelowTransactionalId", "payments",
                "V3AndBelowTopics", List.of(Map.of("Name", "orders", "Partitions", List.of(0)))),
                "AlterTransactionalId payments", "WriteData orders"));
        examples.put(KafkaApi.ADD_OFFSETS_TO_TXN, example(Map.of("TransactionalId", "payments", "GroupId",
                "billing"), "AlterGroup billing", "AlterTransactionalId payments"));
        examples.put(KafkaApi.END_TXN, example(Map.of("TransactionalId", "payments"),
                "AlterTransactionalId payments"));
        examples.put(KafkaApi.TXN_OFFSET_COMMIT, example(Map.of("TransactionalId", "payments", "GroupId",
                "billing", "Topics", List.of(topic)), "AlterGroup billing", "AlterTransactionalId payments",
                "ReadData orders"));
        examples.put(KafkaApi.DESCRIBE_CONFIGS, example(Map.of("Resources", List.of(resource(2, "orders"),
                resource(4, "1"))), "DescribeClusterDynamicConfiguration",
                "DescribeTopicDynamicConfiguration orders"));
        for (KafkaApi alter : List.of(KafkaApi.ALTER_CONFIGS, KafkaApi.INCREMENTAL_ALTER_CONFIGS)) {
            examples.put(alter, example(Map.of("Resources", List.of(resource(2, "orders"), resource(4, "1"))),
                    "AlterClusterDynamicConfiguration", "AlterTopicDynamicConfiguration orders"));
        }
        examples.put(KafkaApi.CREATE_PARTITIONS, example(Map.of("Topics", List.of(Map.of("Name", "orders",
                "Count", 3))), "AlterTopic orders"));
        examples.put(KafkaApi.DELETE_GROUPS, example(Map.of("GroupsNames", List.of("billing")),
                "DeleteGroup billing"));
        return examples;
    }

    // Catches: an idempotent producer without a transactional ID let in unchecked.
    @Test
    void anIdempotentProducerNeedsItsOwnActionOnTheCluster() {
        Granted granted = new Granted();
        assertInstanceOf(Forward.class, decide(granted, KafkaApi.INIT_PRODUCER_ID, 1, Map.of()));
        assertEquals(Set.of("WriteDataIdempotently"), granted.asked);

        Answer answer = assertInstanceOf(Answer.class, decide(new Granted("WriteDataIdempotently"),
                KafkaApi.INIT_PRODUCER_ID, 1, Map.of()));
        assertEquals(KafkaRequestGate.CLUSTER_REFUSED, answer.response().get("ErrorCode"));
        assertEquals(-1L, answer.response().get("ProducerId"));
    }

    // Catches: a refusal that is not a response of its version, which a client could not read.
    @Test
    void everyRefusalIsAResponseKafkaClientsCanRead() {
        examples().forEach((api, example) -> {
            for (int version = api.oldest(); version <= api.newest(); version++) {
                Decision decision = decide(new Granted(example.checks().toArray(String[]::new)), api, version,
                        example.request());
                if (decision instanceof Answer answer) {
                    Map<String, Object> read = read(api.response(), version, answer.response());
                    assertTrue(read.toString().matches(".*ErrorCode=(29|30|31|53)\\b.*"), api + " " + read);
                }
            }
        });
    }

    private static Example example(Map<String, Object> request, String... checks) {
        return new Example(request, List.of(checks));
    }

    private static Map<String, Object> produced(String topic, String records) {
        return Map.of("Name", topic, "PartitionData", List.of(Map.of("Index", 0, "Records",
                ByteBuffer.wrap(HexFormat.of().parseHex(records)))));
    }

    private static Map<String, Object> fetched(String topic) {
        return Map.of("Topic", topic, "Partitions", List.of(Map.of("Partition", 0, "PartitionMaxBytes", 1024)));
    }

    private static Map<String, Object> resource(int type, String name) {
        return Map.of("ResourceType", (byte) type, "ResourceName", name);
    }

    private static Decision decide(Granted granted, KafkaApi api, int version, Map<String, Object> request) {
        return new KafkaRequestGate(granted, BROKER, 9098).decide(api, version,
                read(api.request(), version, request));
    }

    /** {@code message} as it is read once it was sent. */
    private static Map<String, Object> read(KafkaSchema schema, int version, Map<String, Object> message) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        schema.write(message, version, out);
        return schema.read(ByteBuffer.wrap(out.toByteArray()), version);
    }

    private static void assertRoundTrip(KafkaSchema schema, int version, Map<String, Object> message) {
        assertEquals(read(schema, version, message), read(schema, version, read(schema, version, message)));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> entries(Map<String, Object> structure, String field) {
        return (List<Map<String, Object>>) structure.get(field);
    }

    private static List<Object> names(Map<String, Object> structure, String field, String name) {
        List<Object> names = new ArrayList<>();
        entries(structure, field).forEach(entry -> names.add(entry.get(name)));
        return names;
    }

    /** Every permission but those named, as {@code Action} or {@code Action name}; and what was asked for. */
    private static final class Granted implements KafkaRequestGate.Permissions {

        private final Set<String> refused = new TreeSet<>();
        private final Set<String> asked = new TreeSet<>();

        Granted(String... refused) {
            this.refused.addAll(List.of(refused));
        }

        @Override
        public boolean allows(KafkaPermission permission, String name) {
            String check = permission.action().substring("kafka-cluster:".length()) + (name == null ? "" : " " + name);
            asked.add(check);
            return !refused.contains(check);
        }
    }
}
