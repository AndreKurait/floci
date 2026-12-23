package io.floci.aws.services.msk.iam;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The messages in hexadecimal are written by Apache Kafka 3.9's own classes. */
class KafkaSchemaTest {

    private static final String FETCH_V11 = "ffffffff000001f4000000010000040001000000070000000200000001"
            + "00066f7264657273000000010000000300000004" + "0000000000000005ffffffffffffffff00000063"
            + "0000000100036f6c64000000020000000100000002" + "0003617a31";
    private static final String METADATA_V8 = "000000000000000100000001000f666c6f63692d6177732d6d736b2d7800002384ffff"
            + "0001630000000100000001000000066f72646572730000000001000000000000000000010000000200000001000000010000"
            + "000100000001000000008000000080000000";

    // Catches: a field read as another, or out of its place, so that something other than what the broker acts on is
    // checked.
    @Test
    void aRequestIsReadAsKafkaWritesIt() {
        Map<String, Object> fetch = KafkaApi.FETCH.request().read(hex(FETCH_V11), 11);

        assertEquals(-1, fetch.get("ReplicaId"));
        assertEquals((byte) 1, fetch.get("IsolationLevel"));
        assertEquals(7, fetch.get("SessionId"));
        assertEquals(List.of(Map.of("Topic", "orders", "Partitions", List.of(Map.of("Partition", 3,
                "CurrentLeaderEpoch", 4, "FetchOffset", 5L, "LogStartOffset", -1L, "PartitionMaxBytes", 99)))),
                fetch.get("Topics"));
        assertEquals(List.of(Map.of("Topic", "old", "Partitions", List.of(1, 2))), fetch.get("ForgottenTopicsData"));
        assertEquals("az1", fetch.get("RackId"));
        assertNull(KafkaApi.OFFSET_FETCH.request().read(hex("000167ffffffff"), 5).get("Topics"), "every topic");
    }

    // Catches: a message written other than Kafka writes it, which the broker or the client would misread.
    @Test
    void aMessageIsWrittenAsKafkaWritesIt() {
        assertEquals(FETCH_V11, written(KafkaApi.FETCH.request(), KafkaApi.FETCH.request().read(hex(FETCH_V11), 11),
                11));
        assertEquals(METADATA_V8, written(KafkaApi.METADATA.response(),
                KafkaApi.METADATA.response().read(hex(METADATA_V8), 8), 8));
        assertEquals("000167ffffffff", written(KafkaApi.OFFSET_FETCH.request(), Map.of("GroupId", "g"), 5));
        assertEquals("0000" + "0000" + "0000000000000000" + "00", written(KafkaSchema.of(
                "Text:string Number:int16 Long:int64 Flag:bool"), Map.of(), 0), "a missing value is empty or zero");
    }

    // Catches: a request with something in it that was not understood passed on to the broker.
    @Test
    void whatIsNotWhollyUnderstoodIsRefused() {
        refused("the request goes on after its last field", KafkaApi.FETCH.request(), FETCH_V11 + "00");
        for (int length = 0; length < FETCH_V11.length(); length += 2) {
            refused("it ends after " + length / 2 + " bytes", KafkaApi.FETCH.request(),
                    FETCH_V11.substring(0, length));
        }
        KafkaSchema text = KafkaSchema.of("Text:string");
        refused("a null text where there has to be one", text, "ffff");
        refused("a negative length", text, "fffe");
        refused("a length past the end", text, "000361");
        refused("text that is not UTF-8", text, "0001ff");
        KafkaSchema array = KafkaSchema.of("Numbers:int8[]");
        refused("a null array where there has to be one", array, "ffffffff");
        refused("more entries than there are bytes", array, "7fffffff01");
        assertNull(KafkaSchema.of("Bytes:bytes?").read(hex("ffffffff"), 0).get("Bytes"));
    }

    // Catches: a message of a few megabytes that takes gigabytes once it is read, in entries of a byte or two each.
    @Test
    void aMessageListsOnlySoManyEntries() {
        KafkaSchema schema = KafkaSchema.of("Topics[ Name:string Partitions:int8[] ]");
        String twoTopics = "00000002" + "000161" + "00000002" + "0102" + "000162" + "00000001" + "03";

        assertEquals(2, ((List<?>) schema.read(hex(twoTopics), 0, 5).get("Topics")).size(), "two, with three inside");
        assertThrows(KafkaSchema.MalformedMessageException.class, () -> schema.read(hex(twoTopics), 0, 4));
        assertThrows(KafkaSchema.MalformedMessageException.class, () -> schema.read(hex(twoTopics), 0, 1));
    }

    // Catches: a version's fields taken from another version.
    @Test
    void aFieldIsInItsVersionsOnly() {
        KafkaSchema schema = KafkaSchema.of("Always:int8 Until@0-1:int8 From@2+:int8 List@1+[ Inner@2+:int8 ]");

        assertEquals(Map.of("Always", (byte) 1, "Until", (byte) 2), schema.read(hex("0102"), 0));
        assertEquals(Map.of("Always", (byte) 1, "Until", (byte) 2, "List", List.of()),
                schema.read(hex("010200000000"), 1));
        assertEquals(Map.of("Always", (byte) 1, "From", (byte) 2, "List", List.of(Map.of("Inner", (byte) 3))),
                schema.read(hex("01020000000103"), 2));
    }

    // Catches: a request type whose range of versions reaches Kafka's second encoding, which is not read here, or
    // names it twice.
    @Test
    void everyRequestTypeIsKnownByItsKeyInTheVersionsItSays() {
        for (KafkaApi api : KafkaApi.values()) {
            assertEquals(api, KafkaApi.of(api.key()).orElseThrow());
            assertTrue(api.takes(api.oldest()) && api.takes(api.newest()), api.name());
            assertTrue(!api.takes(api.oldest() - 1) && !api.takes(api.newest() + 1), api.name());
        }
        assertTrue(KafkaApi.of(MskIamConnection.API_VERSIONS).isEmpty());
        assertTrue(KafkaApi.of(29).isEmpty(), "DescribeAcls, which IAM clients of MSK may not send");
    }

    private static void refused(String what, KafkaSchema schema, String message) {
        assertThrows(KafkaSchema.MalformedMessageException.class, () -> schema.read(hex(message), 11), what);
    }

    private static ByteBuffer hex(String text) {
        return ByteBuffer.wrap(HexFormat.of().parseHex(text));
    }

    private static String written(KafkaSchema schema, Map<String, Object> message, int version) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        schema.write(message, version, out);
        return HexFormat.of().formatHex(out.toByteArray());
    }
}
