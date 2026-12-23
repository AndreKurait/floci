package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table's resource policy is an authorization input: a refused store write must leave IAM the policy, and the
 * service the revision id, the store holds.
 */
class DynamoDbResourcePolicyCommitTest {
    private static final String REGION = "us-east-1";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String OTHER = "{\"Statement\":[]}";
    /** OTHER as the table keeps it: DynamoDB gives a policy without a Version the default one, 2008-10-17. */
    private static final String OTHER_KEPT = "{\"Version\":\"2008-10-17\",\"Statement\":[]}";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private DynamoDbService service;
    private String arn;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>() {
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
        arn = service.createTable("guarded", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION).getTableArn();
    }

    private String attach(String policy) {
        return service.putResourcePolicy(arn, policy, null, REGION);
    }

    @Test
    void aRefusedFirstPolicyLeavesTheTableWithNone() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> attach(POLICY));

        assertEquals(Optional.empty(), service.storedResourcePolicy(arn));
        assertNull(service.deleteResourcePolicy(arn, null, REGION));
    }

    @Test
    void aRefusedCreationPolicyLeavesTheTableWithNone() {
        TableDefinition table = service.findTable("guarded", REGION).orElseThrow();
        JsonNode document = JacksonConfig.jsonMapper().readTree(POLICY);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.attachCreationPolicy(table, document, REGION));

        assertEquals(Optional.empty(), service.storedResourcePolicy(arn));
        assertNull(table.getResourcePolicy());
        assertNull(table.getResourcePolicyRevisionId());
    }

    @Test
    void aCreationPolicyIsStoredWithTheCreationTimeAsItsRevision() {
        TableDefinition table = service.findTable("guarded", REGION).orElseThrow();

        service.attachCreationPolicy(table, JacksonConfig.jsonMapper().readTree(POLICY), REGION);

        assertEquals(Optional.of(POLICY), service.storedResourcePolicy(arn));
        assertEquals(Long.toString(table.getCreationDateTime().toEpochMilli()),
                service.getResourcePolicy(arn, REGION).revisionId());
    }

    @Test
    void aRefusedReplacementLeavesIamThePolicyAndTheServiceTheRevisionIdTheStoreHolds() {
        String revision = attach(POLICY);
        String stored = service.storedResourcePolicy(arn).orElseThrow();
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> attach(OTHER));

        assertEquals(Optional.of(stored), service.storedResourcePolicy(arn));
        assertEquals(stored, service.getResourcePolicy(arn, REGION).policy());
        assertEquals(revision, service.getResourcePolicy(arn, REGION).revisionId());
        assertNotEquals(OTHER_KEPT, service.storedResourcePolicy(arn).orElseThrow());
    }

    @Test
    void aRefusedDeleteLeavesThePolicyAttached() {
        String revision = attach(POLICY);
        String stored = service.storedResourcePolicy(arn).orElseThrow();
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.deleteResourcePolicy(arn, revision, REGION));

        assertEquals(Optional.of(stored), service.storedResourcePolicy(arn));
        assertEquals(revision, service.getResourcePolicy(arn, REGION).revisionId());
    }

    @Test
    void aWriteAfterARefusedOneStartsFromWhatTheStoreHolds() {
        String first = attach(POLICY);
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> attach(OTHER));
        refuse.set(false);

        String second = attach(OTHER);

        assertTrue(Long.parseLong(second) > Long.parseLong(first));
        assertEquals(OTHER_KEPT, service.getResourcePolicy(arn, REGION).policy());
        assertEquals(second, service.getResourcePolicy(arn, REGION).revisionId());
    }

    @Test
    void thePolicyAndItsRevisionIdAreVolatile() throws NoSuchFieldException {
        assertTrue(Modifier.isVolatile(TableDefinition.class.getDeclaredField("resourcePolicy").getModifiers()));
        assertTrue(Modifier.isVolatile(TableDefinition.class.getDeclaredField("resourcePolicyRevisionId").getModifiers()));
    }
}
