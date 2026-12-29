package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreMemoryService.MemoryDeleted;
import io.floci.aws.services.bedrockagentcorecontrol.model.Memory;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class BedrockAgentCoreMemoryServiceTest {

    private static final String REGION = "us-east-1";
    private static final String KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/mem-key";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/mem-role";
    private static final String STREAM_ARN = "arn:aws:kinesis:us-east-1:000000000000:stream/mem-stream";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final Caller CALLER = Caller.role(ROLE_ARN);

    private final MutableClock clock = new MutableClock();
    private final BedrockAgentCoreMemoryKeys keys = mock(BedrockAgentCoreMemoryKeys.class);
    private BedrockAgentCoreMemoryService service;

    @BeforeEach
    void setUp() {
        service = new BedrockAgentCoreMemoryService(
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), keys, clock);
    }

    private Memory create(String name) {
        return service.create(name, 30, "desc", KEY_ARN, ROLE_ARN, MemorySettings.NONE,
                Map.of("team", "core"), null, REGION, CALLER);
    }

    @Test
    void createPersistsAllFields() {
        Memory memory = create("myMemory");
        assertTrue(memory.getMemoryId().matches("myMemory-[a-zA-Z0-9]{10}"), memory.getMemoryId());
        assertEquals(KEY_ARN, memory.getEncryptionKeyArn());
        assertEquals(ROLE_ARN, memory.getMemoryExecutionRoleArn());
        assertEquals("core", memory.getTags().get("team"));

        Memory fetched = service.get(memory.getMemoryId(), REGION);
        assertEquals(KEY_ARN, fetched.getEncryptionKeyArn());
        assertEquals(ROLE_ARN, fetched.getMemoryExecutionRoleArn());
        assertEquals("core", fetched.getTags().get("team"));
    }

    // Catches: a key used as another caller or for another memory than the one made, asked for again by a request that
    // makes none, or a memory kept with a key AWS KMS refused.
    @Test
    void aMemorysKeyIsUsedAsTheCallerBeforeTheMemoryIsKept() {
        Memory memory = create("keyed");
        verify(keys).use(CALLER, KEY_ARN, service.arn(memory, REGION));
        service.update(memory.getMemoryId(), "other", 60, null, REGION);
        createWith(MemorySettings.NONE);
        verifyNoMoreInteractions(keys);

        doThrow(new AwsException("ValidationException", "refused", 400)).when(keys).use(any(), any(), any());
        assertEquals("refused", assertThrows(AwsException.class, () -> create("refused")).getMessage());
        assertEquals(List.of("keyed", "setMemory"), service.list(null, null, REGION).items().stream()
                .map(Memory::getName).sorted().toList());
    }

    @Test
    void clientTokenReplayReturnsOriginalAndIgnoresNewFields() {
        Memory first = service.create("tokMem", 30, null, null, null, MemorySettings.NONE, null, "tok-1", REGION,
                CALLER);
        Memory replay = service.create("otherName", 60, null, KEY_ARN, ROLE_ARN, MemorySettings.NONE,
                Map.of("late", "tag"), "tok-1", REGION, CALLER);
        assertEquals(first.getMemoryId(), replay.getMemoryId());
        assertEquals("tokMem", replay.getName());
        assertNull(replay.getEncryptionKeyArn());
        assertTrue(replay.getTags().isEmpty());
    }

    @Test
    void updateAppliesFieldsAndLeavesNullsUntouched() {
        Memory memory = create("updMemory");
        service.update(memory.getMemoryId(), null, 90, null, REGION);

        Memory after = service.get(memory.getMemoryId(), REGION);
        assertEquals(90, after.getEventExpiryDuration());
        assertEquals("desc", after.getDescription());
        assertEquals(ROLE_ARN, after.getMemoryExecutionRoleArn());

        service.update(memory.getMemoryId(), "new desc", null,
                "arn:aws:iam::000000000000:role/mem-role-2", REGION);
        after = service.get(memory.getMemoryId(), REGION);
        assertEquals("new desc", after.getDescription());
        assertEquals(90, after.getEventExpiryDuration());
        assertEquals("arn:aws:iam::000000000000:role/mem-role-2", after.getMemoryExecutionRoleArn());
    }

    @Test
    void updateReplacingOmittedClearsNullDescriptionAndRole() {
        Memory memory = create("replMemory");
        service.update(memory.getMemoryId(), null, 45, null, MemorySettings.NONE, true, REGION);

        Memory after = service.get(memory.getMemoryId(), REGION);
        assertEquals(45, after.getEventExpiryDuration());
        assertNull(after.getDescription());
        assertNull(after.getMemoryExecutionRoleArn());
        assertEquals(KEY_ARN, after.getEncryptionKeyArn(), "the encryption key is not updatable, so it stays");
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static MemorySettings settings(String indexedKeys, String namespaceKeys, String streamDelivery) {
        return new MemorySettings(indexedKeys == null ? null : json(indexedKeys),
                namespaceKeys == null ? null : json(namespaceKeys),
                streamDelivery == null ? null : json(streamDelivery));
    }

    private static final String STREAM_DELIVERY = "{\"resources\":[{\"kinesis\":{\"dataStreamArn\":\""
            + STREAM_ARN + "\",\"contentConfigurations\":[{\"type\":\"MEMORY_RECORDS\","
            + "\"level\":\"FULL_CONTENT\"}]}}]}";

    private Memory createWith(MemorySettings settings) {
        return service.create("setMemory", 30, null, null, null, settings, Map.of(), null, REGION, CALLER);
    }

    private void assertRefused(MemorySettings settings, String member) {
        AwsException e = assertThrows(AwsException.class, () -> createWith(settings));
        assertEquals(400, e.getHttpStatus());
        assertEquals("ValidationException", e.getErrorCode());
        assertTrue(e.getMessage().contains(member), e.getMessage());
        assertTrue(service.list(null, null, REGION).items().isEmpty(), "a refused create stores nothing");
    }

    @Test
    void createStoresAndReturnsTheMemorySettings() {
        MemorySettings given = settings("[{\"key\":\"tier\",\"type\":\"STRING\"}]",
                "[{\"key\":\"team\",\"validation\":{\"allowedValues\":[\"a-b_c\",\"d\"],"
                        + "\"regexPattern\":\"[a-z]+\"}}]", STREAM_DELIVERY);
        Memory memory = createWith(given);

        Memory fetched = service.get(memory.getMemoryId(), REGION);
        assertEquals(given.indexedKeys(), fetched.getIndexedKeys());
        assertEquals(given.namespaceKeys(), fetched.getNamespaceKeys());
        assertEquals(given.streamDeliveryResources(), fetched.getStreamDeliveryResources());
    }

    @Test
    void createWithoutSettingsStoresNone() {
        Memory memory = createWith(MemorySettings.NONE);
        assertNull(memory.getIndexedKeys());
        assertNull(memory.getNamespaceKeys());
        assertNull(memory.getStreamDeliveryResources());
    }

    @Test
    void createRefusesValuesOutsideTheApiLimits() {
        assertRefused(settings("[{\"key\":\"tier\",\"type\":\"DATE\"}]", null, null), "indexedKeys[0].type");
        assertRefused(settings("[]", null, null), "indexedKeys");
        assertRefused(settings("[{\"key\":\"bad!\",\"type\":\"STRING\"}]", null, null),
                "indexedKeys[0].key");
        assertRefused(settings(null, "[{\"key\":\"actorId\"}]", null), "namespaceKeys[0].key");
        assertRefused(settings(null, "[{\"key\":\"Team\"}]", null), "namespaceKeys[0].key");
        assertRefused(settings(null, "[{\"key\":\"team\",\"validation\":{\"allowedValues\":[\"A\"]}}]", null),
                "namespaceKeys[0].validation.allowedValues[0]");
        assertRefused(settings(null, null, "{\"resources\":[{\"kinesis\":{\"dataStreamArn\":\"not-an-arn\","
                + "\"contentConfigurations\":[{\"type\":\"MEMORY_RECORDS\"}]}}]}"),
                "streamDeliveryResources.resources[0].kinesis.dataStreamArn");
        assertRefused(settings(null, null, "{\"resources\":[{\"kinesis\":{\"dataStreamArn\":\"" + STREAM_ARN
                + "\",\"contentConfigurations\":[{\"type\":\"SUMMARIES\"}]}}]}"),
                "contentConfigurations[0].type");
    }

    @Test
    void updateAddsIndexedKeysAndNeverRemovesOne() {
        Memory memory = createWith(settings("[{\"key\":\"tier\",\"type\":\"STRING\"}]", null, null));
        service.update(memory.getMemoryId(), null, null, null,
                settings("[{\"key\":\"tier\",\"type\":\"NUMBER\"},{\"key\":\"region\",\"type\":\"STRING\"}]",
                        null, null), false, REGION);

        assertEquals(json("[{\"key\":\"tier\",\"type\":\"STRING\"},{\"key\":\"region\",\"type\":\"STRING\"}]"),
                service.get(memory.getMemoryId(), REGION).getIndexedKeys());
    }

    @Test
    void updateReplacesNamespaceKeysAndStreamDeliveryOnlyWhenGiven() {
        Memory memory = createWith(settings(null, "[{\"key\":\"team\"}]", STREAM_DELIVERY));

        service.update(memory.getMemoryId(), "other", null, null, MemorySettings.NONE, false, REGION);
        Memory untouched = service.get(memory.getMemoryId(), REGION);
        assertEquals(json("[{\"key\":\"team\"}]"), untouched.getNamespaceKeys());
        assertEquals(json(STREAM_DELIVERY), untouched.getStreamDeliveryResources());

        service.update(memory.getMemoryId(), null, null, null,
                settings(null, "[{\"key\":\"env\"}]", "{\"resources\":[]}"), false, REGION);
        Memory replaced = service.get(memory.getMemoryId(), REGION);
        assertEquals(json("[{\"key\":\"env\"}]"), replaced.getNamespaceKeys());
        assertEquals(json("{\"resources\":[]}"), replaced.getStreamDeliveryResources());
    }

    @Test
    void refusedUpdateOfSettingsAppliesNothing() {
        Memory memory = createWith(settings("[{\"key\":\"tier\",\"type\":\"STRING\"}]",
                "[{\"key\":\"team\"}]", null));
        AwsException e = assertThrows(AwsException.class, () -> service.update(memory.getMemoryId(), "should-not-stick",
                null, null, settings("[{\"key\":\"region\",\"type\":\"STRING\"}]", "[{\"key\":\"sessionId\"}]", null),
                false, REGION));
        assertEquals(400, e.getHttpStatus());
        assertTrue(e.getMessage().contains("namespaceKeys[0].key"), e.getMessage());

        Memory after = service.get(memory.getMemoryId(), REGION);
        assertNull(after.getDescription());
        assertEquals(json("[{\"key\":\"tier\",\"type\":\"STRING\"}]"), after.getIndexedKeys());
        assertEquals(json("[{\"key\":\"team\"}]"), after.getNamespaceKeys());
    }

    @Test
    void updateNamesAddIndexedKeysWhenItRefusesThem() {
        Memory memory = createWith(MemorySettings.NONE);
        AwsException e = assertThrows(AwsException.class, () -> service.update(memory.getMemoryId(), null, null, null,
                settings("[{\"key\":\"tier\",\"type\":\"DATE\"}]", null, null), false, REGION));
        assertTrue(e.getMessage().contains("addIndexedKeys[0].type"), e.getMessage());
    }

    @Test
    void updateReplacingOmittedStoresTheSettingsExactlyAsGiven() {
        Memory memory = createWith(settings("[{\"key\":\"tier\",\"type\":\"STRING\"}]",
                "[{\"key\":\"team\"}]", STREAM_DELIVERY));

        service.update(memory.getMemoryId(), null, 45, null,
                settings("[{\"key\":\"region\",\"type\":\"NUMBER\"}]", null, null), true, REGION);
        Memory after = service.get(memory.getMemoryId(), REGION);
        assertEquals(json("[{\"key\":\"region\",\"type\":\"NUMBER\"}]"), after.getIndexedKeys());
        assertNull(after.getNamespaceKeys());
        assertNull(after.getStreamDeliveryResources());
    }

    @Test
    void updateRejectsOutOfRangeExpiry() {
        Memory memory = create("badUpd");
        for (int v : new int[]{2, 366}) {
            AwsException e = assertThrows(AwsException.class,
                    () -> service.update(memory.getMemoryId(), null, v, null, REGION));
            assertEquals(400, e.getHttpStatus());
        }
        assertEquals(30, service.get(memory.getMemoryId(), REGION).getEventExpiryDuration());
    }

    @Test
    void rejectedUpdateAppliesNothing() {
        Memory memory = create("atomicUpd");
        AwsException e = assertThrows(AwsException.class, () -> service.update(
                memory.getMemoryId(), "should-not-stick", 999,
                "arn:aws:iam::000000000000:role/should-not-stick", REGION));
        assertEquals(400, e.getHttpStatus());

        Memory after = service.get(memory.getMemoryId(), REGION);
        assertEquals("desc", after.getDescription());
        assertEquals(30, after.getEventExpiryDuration());
        assertEquals(ROLE_ARN, after.getMemoryExecutionRoleArn());
    }

    @Test
    void deleteIsIdempotentByClientToken() {
        Memory memory = create("myMemory");
        String id = memory.getMemoryId();
        assertEquals("DELETING", service.delete(id, "del-1", REGION).getStatus());
        // Replayed delete with the same token succeeds instead of 404ing.
        assertEquals("DELETING", service.delete(id, "del-1", REGION).getStatus());
        // A different token against the now-missing id still 404s.
        assertEquals(404, assertThrows(AwsException.class,
                () -> service.delete(id, "other", REGION)).getHttpStatus());
    }

    @Test
    void deleteAnnouncesTheMemoryOnceAndNotOnReplay() {
        List<MemoryDeleted> deleted = new ArrayList<>();
        service = new BedrockAgentCoreMemoryService(
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), keys, clock, deleted::add);
        String id = create("myMemory").getMemoryId();
        service.delete(id, "del-1", REGION);
        service.delete(id, "del-1", REGION);
        assertEquals(List.of(new MemoryDeleted(id)), deleted);
    }

    @Test
    void failedEventCleanupLeavesTheMemoryForARetry() {
        AtomicBoolean cleanupFails = new AtomicBoolean(true);
        List<MemoryDeleted> deleted = new ArrayList<>();
        service = new BedrockAgentCoreMemoryService(
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), keys, clock, event -> {
                    if (cleanupFails.get()) {
                        throw new IllegalStateException("events file write failed");
                    }
                    deleted.add(event);
                });
        String id = create("myMemory").getMemoryId();

        assertThrows(IllegalStateException.class, () -> service.delete(id, "del-1", REGION));
        assertEquals(id, service.get(id, REGION).getMemoryId());

        cleanupFails.set(false);
        assertEquals("DELETING", service.delete(id, "del-1", REGION).getStatus());
        assertEquals(List.of(new MemoryDeleted(id)), deleted);
    }

    @Test
    @Timeout(10)
    void deleteWaitsForAnEventWriteInProgress() throws InterruptedException {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        service = new BedrockAgentCoreMemoryService(
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), keys, clock,
                event -> order.add("cleanup"));
        String id = create("myMemory").getMemoryId();
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread writer = new Thread(() -> service.writeEvent(id, REGION, () -> {
            writing.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            order.add("write");
        }));
        writer.start();
        writing.await();

        Thread deleter = new Thread(() -> service.delete(id, null, REGION));
        deleter.start();
        while (deleter.isAlive() && deleter.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
        release.countDown();
        writer.join();
        deleter.join();

        assertEquals(List.of("write", "cleanup"), order);
    }

    @Test
    void deleteTokenExpiresAfterWindowReturns404() {
        Memory memory = create("myMemory");
        String id = memory.getMemoryId();
        assertEquals("DELETING", service.delete(id, "del-1", REGION).getStatus());

        clock.advance(DeletedTokenLedger.TTL.plusSeconds(1));

        assertEquals(404, assertThrows(AwsException.class,
                () -> service.delete(id, "del-1", REGION)).getHttpStatus());
    }

    @Test
    void tagOperationsRoundTripThroughTheArn() {
        Memory memory = create("tagMemory");
        String arn = service.arn(memory, REGION);

        assertEquals(Map.of("team", "core"), service.getTagsByArn(REGION, arn));

        service.tagByArn(REGION, arn, Map.of("env", "prod"));
        assertEquals("prod", service.getTagsByArn(REGION, arn).get("env"));
        assertEquals("core", service.getTagsByArn(REGION, arn).get("team"));

        service.untagByArn(REGION, arn, List.of("env"));
        assertNull(service.getTagsByArn(REGION, arn).get("env"));
        assertEquals("core", service.getTagsByArn(REGION, arn).get("team"));
    }

    @Test
    void findByArnRejectsNonMemoryArnAndUnknownId() {
        AwsException wrongType = assertThrows(AwsException.class, () -> service.getTagsByArn(REGION,
                "arn:aws:bedrock-agentcore:us-east-1:000000000000:gateway/gw-abc1234567"));
        assertEquals(400, wrongType.getHttpStatus());

        AwsException unknown = assertThrows(AwsException.class, () -> service.getTagsByArn(REGION,
                "arn:aws:bedrock-agentcore:us-east-1:000000000000:memory/nosuchmem-abc1234567"));
        assertEquals(404, unknown.getHttpStatus());
    }
}
