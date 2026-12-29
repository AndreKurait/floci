package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A table and its stream keep the unique ID of each user their policies name. AWS's evaluation suite records that a
 * deleted principal is "lazily rewritten" to its ID, "a read-time substitution" that leaves the revision ID, and that
 * the same policy put again keeps the revision ID too.
 */
class DynamoDbPolicyPrincipalIdsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String NAME = "kept";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path tempDir;

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>() {
        @Override
        public synchronized void put(String key, TableDefinition value) {
            if (refuse.get()) {
                throw new IllegalStateException("the table store refused the write");
            }
            super.put(key, value);
        }
    };
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private IamService iam;
    private IamUser dev;
    private DynamoDbService service;
    private String table;
    private String stream;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, regions, Clock.systemUTC());
        dev = iam.createUser("dev", "/");
        service = service();
        table = service.createTable(NAME, List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION).getTableArn();
        stream = service.enableStream(NAME, "NEW_IMAGE", REGION).getStreamArn();
        service.putResourcePolicy(NAME, tablePolicy(DEV), REGION);
        service.putStreamResourcePolicy(stream, streamPolicy(DEV), REGION);
    }

    /** A service over the stored tables, as one started again has it. */
    private DynamoDbService service() {
        DynamoDbService started = new DynamoDbService(DynamoDbNativeEngine.V2, tables, new InMemoryStorage<>(),
                regions, new DynamoDbStreamService(JSON, tables));
        started.policyPrincipals(iam);
        return started;
    }

    @Test
    void aDeletedUserIsShownByItsIdAndTheRevisionStays() {
        assertNames(DEV);
        String revision = revision();

        iam.deleteUser("dev");
        assertNames(dev.getUserId());
        iam.createUser("dev", "/");

        assertNames(dev.getUserId());
        assertEquals(revision, revision());
    }

    @Test
    void thePolicyPutAgainNamesTheUserMadeAgain() {
        String revision = revision();
        assertEquals(revision, service.putResourcePolicy(NAME, tablePolicy(DEV), REGION));
        makeDevAgain();

        assertNotEquals(revision, service.putResourcePolicy(NAME, tablePolicy(DEV), REGION));
        service.putStreamResourcePolicy(stream, streamPolicy(DEV), REGION);

        assertNames(DEV);
    }

    /** A stack's rollback puts back what was shown, which names the user by its ID. */
    @Test
    void aPolicyPutBackAsItWasShownNamesTheUserOfBefore() {
        makeDevAgain();
        String shown = service.resourcePolicyOf(NAME, REGION).orElseThrow();
        String streamShown = service.streamResourcePolicyOf(stream, REGION).orElseThrow();
        service.putResourcePolicy(NAME, tablePolicy(DEV), REGION);
        service.putStreamResourcePolicy(stream, streamPolicy(DEV), REGION);

        service.restoreResourcePolicy(NAME, shown, REGION);
        service.restoreStreamResourcePolicy(stream, streamShown, REGION);

        assertNames(dev.getUserId());
    }

    @Test
    void aRefusedWriteLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.putResourcePolicy(NAME, tablePolicy(DEV), REGION));
        assertThrows(IllegalStateException.class,
                () -> service.putStreamResourcePolicy(stream, streamPolicy(DEV), REGION));
        assertThrows(IllegalStateException.class, () -> service.deleteResourcePolicy(NAME, null, REGION));

        assertNames(dev.getUserId());
    }

    @Test
    void theIdsAreStoredWithTheTable() {
        makeDevAgain();
        String key = tables.keys().iterator().next();
        TableDefinition read = JSON.readValue(JSON.writeValueAsString(tables.get(key).orElseThrow()),
                TableDefinition.class);
        tables.put(key, read);

        service = service();

        assertNames(dev.getUserId());
        service.deleteResourcePolicy(NAME, null, REGION);
        assertNull(read.getResourcePolicyPrincipalIds());
    }

    /** A policy stored before the IDs were kept is read as it is; put again, it gets them under its revision ID. */
    @Test
    void aPolicyStoredWithoutTheIdsGetsThemWhenItIsPutAgain() {
        TableDefinition stored = tables.scan(key -> true).getFirst();
        stored.setResourcePolicyPrincipalIds(null);
        makeDevAgain();
        assertEquals(DEV, principal(service.storedResourcePolicy(table).orElseThrow()));
        String revision = revision();

        assertEquals(revision, service.putResourcePolicy(NAME, tablePolicy(DEV), REGION));

        assertEquals(Map.of(DEV, iam.getUser("dev").getUserId()), stored.getResourcePolicyPrincipalIds());
    }

    private void makeDevAgain() {
        iam.deleteUser("dev");
        iam.createUser("dev", "/");
    }

    private String revision() {
        return service.getResourcePolicy(NAME, table, REGION).revisionId();
    }

    /** The principal of the table's and the stream's policy, for the reading request, a stack and IAM alike. */
    private void assertNames(String principal) {
        assertEquals(principal, principal(service.getResourcePolicy(NAME, table, REGION).policy()));
        assertEquals(principal, principal(service.resourcePolicyOf(NAME, REGION).orElseThrow()));
        assertEquals(principal, principal(service.storedResourcePolicy(table).orElseThrow()));
        assertEquals(principal, principal(service.streamResourcePolicyOf(stream, REGION).orElseThrow()));
        assertEquals(principal, principal(service.storedResourcePolicy(stream).orElseThrow()));
    }

    private static String principal(String policy) {
        return JSON.readTree(policy).at("/Statement/0/Principal/AWS").stringValue();
    }

    private String tablePolicy(String principal) {
        return policy(principal, "dynamodb:GetItem", table);
    }

    private String streamPolicy(String principal) {
        return policy(principal, "dynamodb:GetRecords", stream);
    }

    private static String policy(String principal, String action, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"%s",
                  "Resource":"%s"}]}""".formatted(principal, action, resource);
    }
}
