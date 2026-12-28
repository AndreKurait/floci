package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.kinesis.model.KinesisConsumer;
import io.floci.aws.services.kinesis.model.KinesisShard;
import io.floci.aws.services.kinesis.model.KinesisStream;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that {@code putRecordForAccount} resolves, persists, and legacy-migrates against the SPECIFIED
 * account rather than the ambient/default one, so an out-of-request-scope producer (TTL sweep, CDC
 * forwarding) never writes into another tenant's same-named stream and keeps working after an upgrade
 * from unprefixed (pre-multi-account) storage. Real {@link KinesisService} over in-memory account-aware
 * storage (no Vert.x → runs in the offline sandbox).
 */
class KinesisServiceAccountTest {

    private static final String KEY_S = "us-east-1::s";
    // jsr310 module registered so cloning a shard's Instant (creationTimestamp) round-trips.
    private final ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
            .findAndAddModules()
            .build();

    private KinesisService serviceOver(AccountAwareStorageBackend<KinesisStream> streams) {
        return new KinesisService(streams, AccountAwareStorageBackend.inMemory("000000000000"),
                mock(RegionResolver.class));
    }

    private static int recordCount(KinesisStream stream) {
        return stream.getShards().stream().mapToInt(KinesisShard::recordCount).sum();
    }

    private KinesisStream cloneStream(KinesisStream template) {
        try {
            return mapper.treeToValue(mapper.valueToTree(template), KinesisStream.class);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void putRecordForAccountResolvesAgainstThatAccountNotDefault() {
        KinesisService svc = serviceOver(AccountAwareStorageBackend.inMemory("000000000000"));
        svc.createStream("s", 1, "us-east-1"); // created in the ambient/default account (000000000000)
        byte[] data = "x".getBytes(StandardCharsets.UTF_8);

        assertNotNull(svc.putRecord("s", data, "pk", "us-east-1"));
        assertNotNull(svc.putRecordForAccount(null, "s", data, "pk", "us-east-1"));
        assertNotNull(svc.putRecordForAccount("000000000000", "s", data, "pk", "us-east-1"));

        AwsException ex = assertThrows(AwsException.class,
                () -> svc.putRecordForAccount("111111111111", "s", data, "pk", "us-east-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    @Test
    void putRecordForAccountPersistsToThatAccountPartition() {
        AccountAwareStorageBackend<KinesisStream> streams = AccountAwareStorageBackend.inMemory("000000000000");
        KinesisService svc = serviceOver(streams);
        svc.createStream("s", 1, "us-east-1"); // in the default account
        // Seed an INDEPENDENT same-named stream in account 111 (deep copy so the append can't leak back).
        KinesisStream in111 = cloneStream(streams.getForAccount("000000000000", KEY_S).orElseThrow());
        streams.putForAccount("111111111111", KEY_S, in111);

        svc.putRecordForAccount("111111111111", "s", "x".getBytes(StandardCharsets.UTF_8), "pk", "us-east-1");

        // Persisted into account 111's partition only; the default partition is untouched. (A regression
        // that used the ambient put would land the record in the default account here.)
        assertEquals(1, recordCount(streams.getForAccount("111111111111", KEY_S).orElseThrow()));
        assertEquals(0, recordCount(streams.getForAccount("000000000000", KEY_S).orElseThrow()));
    }

    @Test
    void putRecordForAccountMigratesLegacyUnprefixedStream() {
        // Upgrade scenario: a pre-multi-account (unprefixed) stream owned by account 111 exists in the
        // raw delegate. An out-of-request-scope forward for 111 must migrate + use it, not drop as RNF.
        InMemoryStorage<String, KinesisStream> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<KinesisStream> streams = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        KinesisService svc = serviceOver(streams);

        // Build a shard-carrying stream (via createStream on a throwaway key) and place a copy under the
        // UNPREFIXED legacy key, owned (by ARN) by account 111.
        KinesisStream legacy = cloneStream(svc.createStream("tmpl", 1, "us-east-1"));
        legacy.setStreamArn("arn:aws:kinesis:us-east-1:111111111111:stream/s2");
        raw.put("us-east-1::s2", legacy); // unprefixed = legacy pre-multi-account data

        // Migrates on write and appends; no ResourceNotFoundException.
        assertNotNull(svc.putRecordForAccount("111111111111", "s2", "x".getBytes(StandardCharsets.UTF_8),
                "pk", "us-east-1"));
        // The record is now in account 111's partition (migrated).
        assertEquals(1, recordCount(streams.getForAccount("111111111111", "us-east-1::s2").orElseThrow()));
    }

    @Test
    void findStreamKeyReadsTheKeyOfAnUnmigratedLegacyStreamOfThatAccountOnly() {
        InMemoryStorage<String, KinesisStream> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<KinesisStream> streams = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        KinesisService svc = serviceOver(streams);
        KinesisStream legacy = cloneStream(svc.createStream("tmpl", 1, "us-east-1"));
        legacy.setStreamArn("arn:aws:kinesis:us-east-1:111111111111:stream/s2");
        legacy.setEncryptionType("KMS");
        legacy.setKeyId("alias/stream-key");
        raw.put("us-east-1::s2", legacy);

        assertEquals("alias/stream-key",
                svc.findStreamKey("arn:aws:kinesis:us-east-1:111111111111:stream/s2").orElseThrow());
        assertTrue(svc.findStreamKey("arn:aws:kinesis:us-east-1:222222222222:stream/s2").isEmpty());
    }

    @Test
    void findStreamKeyLeavesAnUnmigratedLegacyStreamWhereItIsWhicheverAccountAsksForIt() {
        InMemoryStorage<String, KinesisStream> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<KinesisStream> streams = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        KinesisService svc = serviceOver(streams);
        KinesisStream legacy = cloneStream(svc.createStream("tmpl", 1, "us-east-1"));
        legacy.setStreamArn("arn:aws:kinesis:us-east-1:111111111111:stream/s2");
        legacy.setEncryptionType("KMS");
        legacy.setKeyId("alias/stream-key");
        raw.put("us-east-1::s2", legacy);

        svc.findStreamKey("arn:aws:kinesis:us-east-1:111111111111:stream/s2");
        svc.findStreamKey("arn:aws:kinesis:us-east-1:222222222222:stream/s2");

        assertTrue(raw.get("us-east-1::s2").isPresent());
        assertTrue(streams.getForAccount("111111111111", "us-east-1::s2").isEmpty());
        assertTrue(streams.getForAccount("222222222222", "us-east-1::s2").isEmpty());
    }

    // --- Entries stored before accounts, under a key with no account prefix ---

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String OWNER_STREAM_ARN = "arn:aws:kinesis:us-east-1:111111111111:stream/s2";
    private static final String OWNER_CONSUMER_ARN = OWNER_STREAM_ARN + "/consumer/c:1";
    private static final String BARE_STREAM_KEY = "us-east-1::s2";
    private static final String BARE_CONSUMER_KEY = "us-east-1::" + OWNER_CONSUMER_ARN;

    private final RequestContext request = new RequestContext();
    private final InMemoryStorage<String, KinesisStream> rawStreams = new InMemoryStorage<>();
    private final InMemoryStorage<String, KinesisConsumer> rawConsumers = new InMemoryStorage<>();

    @SuppressWarnings("unchecked")
    private Instance<RequestContext> requests() {
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(request);
        return instance;
    }

    /** A service over the raw stores, as the first start after an upgrade builds it. */
    private KinesisService serviceOverRawStores() {
        return new KinesisService(new AccountAwareStorageBackend<>(rawStreams, requests(), DEFAULT_ACCOUNT),
                new AccountAwareStorageBackend<>(rawConsumers, requests(), DEFAULT_ACCOUNT),
                mock(RegionResolver.class));
    }

    private KinesisStream storedStream(String streamArn, String keyId) {
        KinesisStream stream = cloneStream(serviceOver(AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT))
                .createStream("tmpl", 1, "us-east-1"));
        stream.setStreamArn(streamArn);
        stream.setKeyId(keyId);
        return stream;
    }

    private void assertNoStreamFor(KinesisService svc, String account) {
        request.setAccountId(account);
        AwsException ex = assertThrows(AwsException.class, () -> svc.describeStream("s2", "us-east-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    private String streamKeyIdFor(KinesisService svc, String account) {
        request.setAccountId(account);
        return svc.describeStream("s2", "us-east-1").getKeyId();
    }

    private void assertNoConsumerFor(KinesisService svc, String account, String consumerArn) {
        request.setAccountId(account);
        AwsException ex = assertThrows(AwsException.class,
                () -> svc.describeStreamConsumer(null, null, consumerArn, "us-east-1"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
    }

    private String consumerNameFor(KinesisService svc, String account, String consumerArn) {
        request.setAccountId(account);
        return svc.describeStreamConsumer(null, null, consumerArn, "us-east-1").getConsumerName();
    }

    private List<String> consumerNamesFor(KinesisService svc, String account) {
        request.setAccountId(account);
        return svc.listStreamConsumers(OWNER_STREAM_ARN, "us-east-1").stream()
                .map(KinesisConsumer::getConsumerName).toList();
    }

    @Test
    void aStreamStoredBeforeAccountsIsFoundByTheAccountItsArnNamesAfterARestartAndByNoOther() {
        rawStreams.put(BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "owned"));

        KinesisService svc = serviceOverRawStores();

        assertNoStreamFor(svc, DEFAULT_ACCOUNT);
        assertNoStreamFor(svc, OTHER);
        assertEquals("owned", streamKeyIdFor(svc, OWNER));
        assertEquals(Set.of(OWNER + "/" + BARE_STREAM_KEY), rawStreams.keys());
    }

    @Test
    void anotherAccountAskingFirstDoesNotGetAStreamStoredBeforeAccountsAndTheOwnerStillFindsIt() {
        KinesisService svc = serviceOverRawStores();
        rawStreams.put(BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "owned"));

        assertNoStreamFor(svc, OTHER);
        assertNoStreamFor(svc, DEFAULT_ACCOUNT);
        assertEquals(Set.of(BARE_STREAM_KEY), rawStreams.keys());
        assertEquals("owned", streamKeyIdFor(svc, OWNER));
        assertEquals(Set.of(OWNER + "/" + BARE_STREAM_KEY), rawStreams.keys());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"not-an-arn", "arn:aws:kinesis:us-east-1::stream/s2",
            "arn:aws:kinesis:us-east-1:12345:stream/s2", "arn:aws:kinesis:us-east-1:abcdefghijkl:stream/s2"})
    void aStreamWhoseArnNamesNoUsableAccountBelongsToTheDefaultAccountOnly(String streamArn) {
        rawStreams.put(BARE_STREAM_KEY, storedStream(streamArn, "unnamed"));

        KinesisService svc = serviceOverRawStores();

        assertNoStreamFor(svc, OWNER);
        assertNoStreamFor(svc, OTHER);
        assertEquals("unnamed", streamKeyIdFor(svc, DEFAULT_ACCOUNT));
        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + BARE_STREAM_KEY), rawStreams.keys());
    }

    @Test
    void whereTheArnsAccountAlreadyHoldsTheStreamItsStreamStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        rawStreams.put(BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "stale"));
        rawStreams.put(OWNER + "/" + BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "current"));

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, () -> serviceOverRawStores()));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + BARE_STREAM_KEY), rawStreams.keys()),
                () -> assertEquals("current", streamKeyIdFor(serviceOverRawStores(), OWNER)),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void aConsumerStoredBeforeAccountsIsFoundByTheAccountItsArnNamesAfterARestartAndByNoOther() {
        rawStreams.put(OWNER + "/" + BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "owned"));
        rawConsumers.put(BARE_CONSUMER_KEY, new KinesisConsumer("owned", OWNER_CONSUMER_ARN, OWNER_STREAM_ARN));

        KinesisService svc = serviceOverRawStores();

        assertNoConsumerFor(svc, DEFAULT_ACCOUNT, OWNER_CONSUMER_ARN);
        assertNoConsumerFor(svc, OTHER, OWNER_CONSUMER_ARN);
        assertEquals("owned", consumerNameFor(svc, OWNER, OWNER_CONSUMER_ARN));
        assertEquals(Set.of(OWNER + "/" + BARE_CONSUMER_KEY), rawConsumers.keys());
    }

    @Test
    void anotherAccountAskingFirstDoesNotGetAConsumerStoredBeforeAccountsAndTheOwnerStillFindsIt() {
        rawStreams.put(OWNER + "/" + BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "owned"));
        KinesisService svc = serviceOverRawStores();
        rawConsumers.put(BARE_CONSUMER_KEY, new KinesisConsumer("owned", OWNER_CONSUMER_ARN, OWNER_STREAM_ARN));

        assertNoConsumerFor(svc, OTHER, OWNER_CONSUMER_ARN);
        assertNoConsumerFor(svc, DEFAULT_ACCOUNT, OWNER_CONSUMER_ARN);
        assertEquals(Set.of(BARE_CONSUMER_KEY), rawConsumers.keys());
        assertEquals("owned", consumerNameFor(svc, OWNER, OWNER_CONSUMER_ARN));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"not-an-arn", "arn:aws:kinesis:us-east-1::stream/s2/consumer/c:1",
            "arn:aws:kinesis:us-east-1:12345:stream/s2/consumer/c:1",
            "arn:aws:kinesis:us-east-1:abcdefghijkl:stream/s2/consumer/c:1"})
    void aConsumerWhoseArnNamesNoUsableAccountBelongsToTheDefaultAccountOnly(String consumerArn) {
        // Each account finds the stream, so only the consumer's own account decides who sees the consumer.
        for (String account : List.of(DEFAULT_ACCOUNT, OWNER, OTHER)) {
            rawStreams.put(account + "/" + BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "shared"));
        }
        rawConsumers.put("us-east-1::c1", new KinesisConsumer("unnamed", consumerArn, OWNER_STREAM_ARN));

        KinesisService svc = serviceOverRawStores();

        assertEquals(List.of(), consumerNamesFor(svc, OWNER));
        assertEquals(List.of(), consumerNamesFor(svc, OTHER));
        assertEquals(List.of("unnamed"), consumerNamesFor(svc, DEFAULT_ACCOUNT));
        assertEquals(Set.of(DEFAULT_ACCOUNT + "/us-east-1::c1"), rawConsumers.keys());
    }

    @Test
    void whereTheArnsAccountAlreadyHoldsTheConsumerItsConsumerStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        rawStreams.put(OWNER + "/" + BARE_STREAM_KEY, storedStream(OWNER_STREAM_ARN, "owned"));
        rawConsumers.put(BARE_CONSUMER_KEY, new KinesisConsumer("stale", OWNER_CONSUMER_ARN, OWNER_STREAM_ARN));
        rawConsumers.put(OWNER + "/" + BARE_CONSUMER_KEY,
                new KinesisConsumer("current", OWNER_CONSUMER_ARN, OWNER_STREAM_ARN));

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, () -> serviceOverRawStores()));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + BARE_CONSUMER_KEY), rawConsumers.keys()),
                () -> assertEquals("current",
                        consumerNameFor(serviceOverRawStores(), OWNER, OWNER_CONSUMER_ARN)),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }
}
