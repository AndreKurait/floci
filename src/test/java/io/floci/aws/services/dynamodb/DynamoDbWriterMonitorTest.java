package io.floci.aws.services.dynamodb;

import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every write that stores a table takes the table's control lock, the one the tag calls take, so none of them can
 * store the tags of a tag write that is still being committed. A tag write is held inside the store; the other write
 * must wait behind it, and when both finish the table holds the new tag and the other write's change.
 */
class DynamoDbWriterMonitorTest {
    private static final String REGION = "us-east-1";

    enum Writer { UPDATE_TTL, CONTRIBUTOR_INSIGHTS, CONTINUOUS_BACKUPS, REPLICAS, ENSURE_GLOBAL, PUT_POLICY,
        DELETE_POLICY }

    private final AtomicBoolean armed = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private InMemoryStorage<String, TableDefinition> tables;
    private DynamoDbService service;
    private String arn;

    @BeforeEach
    void setUp() {
        tables = new InMemoryStorage<>() {
            @Override
            public void put(String key, TableDefinition value) {
                holdWhenArmed();
                super.put(key, value);
            }

            @Override
            public void putAllAtomically(Map<String, TableDefinition> entries) {
                holdWhenArmed();
                super.putAllAtomically(entries);
            }

            /** Holds the first write after {@code armed} is set, outside the store's own monitor. */
            private void holdWhenArmed() {
                if (armed.getAndSet(false)) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS), "the gated write was never released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
            }
        };
        service = new DynamoDbService(tables);
        arn = service.createTable("tagged", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION).getTableArn();
        service.tagResource(arn, Map.of("env", "prod"), REGION);
        service.putResourcePolicy("tagged", policy("2012-10-17", "setup"), REGION);
    }

    /**
     * A one-statement policy already in the form the service keeps a policy in, the form DynamoDB returns it in
     * ({@code Statement} always a list), so the stored text is the text put.
     */
    private String policy(String version, String sid) {
        return "{\"Version\":\"" + version + "\",\"Statement\":[{\"Sid\":\"" + sid + "\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},\"Action\":\"dynamodb:GetItem\","
                + "\"Resource\":\"" + arn + "\"}]}";
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriterWaitsForATagWriteInFlight(Writer writer) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            armed.set(true);
            Future<?> tagging = pool.submit(() -> service.tagResource(arn, Map.of("owner", "ops"), REGION));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                switch (writer) {
                    case UPDATE_TTL -> service.updateTimeToLive("tagged", "expires", true, REGION);
                    case CONTRIBUTOR_INSIGHTS ->
                            service.updateContributorInsights("tagged", null, true, null, REGION);
                    case CONTINUOUS_BACKUPS -> service.updateContinuousBackups("tagged", true, null, REGION);
                    case REPLICAS -> service.applyReplicaUpdates("tagged", List.of("eu-west-1"), List.of(), REGION);
                    case ENSURE_GLOBAL -> service.ensureGlobalTable("tagged", REGION);
                    case PUT_POLICY -> service.putResourcePolicy("tagged", policy("2008-10-17", "put"), REGION);
                    case DELETE_POLICY -> service.deleteResourcePolicy("tagged", null, REGION);
                }
            });
            awaitBlockedOrDone(thread, write);
            assertFalse(write.isDone(), writer + " ran while a tag write was in flight");

            release.countDown();
            tagging.get(10, TimeUnit.SECONDS);
            write.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        TableDefinition stored = tables.scan(key -> true).getFirst();
        assertEquals(Map.of("env", "prod", "owner", "ops"), service.listTagsOfResource(arn, REGION));
        switch (writer) {
            case UPDATE_TTL -> assertTrue(stored.isTtlEnabled());
            case CONTRIBUTOR_INSIGHTS -> assertTrue(stored.getContributorInsights().isEnabled());
            case CONTINUOUS_BACKUPS -> assertTrue(stored.isPointInTimeRecoveryEnabled());
            case REPLICAS -> assertTrue(stored.getReplicaRegions().contains("eu-west-1"));
            case ENSURE_GLOBAL -> assertEquals(REGION, stored.getGlobalTableHomeRegion());
            case PUT_POLICY -> assertEquals(policy("2008-10-17", "put"), stored.getResourcePolicy());
            case DELETE_POLICY -> assertNull(stored.getResourcePolicy());
        }
    }
}
