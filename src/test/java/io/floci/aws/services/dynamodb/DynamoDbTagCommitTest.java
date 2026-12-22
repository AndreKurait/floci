package io.floci.aws.services.dynamodb;

import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
class DynamoDbTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");

    private final AtomicBoolean refuse = new AtomicBoolean();
    private InMemoryStorage<String, TableDefinition> tables;
    private DynamoDbService service;
    private String arn;

    @BeforeEach
    void setUp() {
        tables = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, TableDefinition value) {
                refuseWhenAsked();
                super.put(key, value);
            }

            @Override
            public synchronized void putAllAtomically(Map<String, TableDefinition> entries) {
                refuseWhenAsked();
                super.putAllAtomically(entries);
            }

            private void refuseWhenAsked() {
                if (refuse.get()) {
                    throw new IllegalStateException("the table store refused the write");
                }
            }
        };
        service = new DynamoDbService(tables);
        arn = service.createTable("tagged", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION).getTableArn();
        service.tagResource(arn, SEED, REGION);
    }

    private Map<String, String> read(boolean viaStoredTags) {
        return viaStoredTags ? service.storedTags(arn) : service.listTagsOfResource(arn, REGION);
    }

    private Map<String, String> held() {
        return tables.scan(key -> true).getFirst().getTags();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x"), REGION));

        assertEquals(SEED, read(viaStoredTags));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.untagResource(arn, List.of("env", "team"), REGION));

        assertEquals(SEED, read(viaStoredTags));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev"), REGION));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("team"), REGION));
        refuse.set(false);

        service.tagResource(arn, Map.of("owner", "ops"), REGION);

        Map<String, String> expected = Map.of("env", "prod", "team", "blue", "owner", "ops");
        assertEquals(expected, read(false));
        assertEquals(expected, read(true));
    }

    @Test
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook() {
        Map<String, String> before = held();

        service.tagResource(arn, Map.of("env", "dev"), REGION);
        Map<String, String> middle = held();
        service.untagResource(arn, List.of("team"), REGION);

        assertEquals(SEED, before);
        assertEquals(Map.of("env", "dev", "team", "blue"), middle);
        assertEquals(Map.of("env", "dev"), read(true));
        assertNotSame(before, middle);
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }
}
