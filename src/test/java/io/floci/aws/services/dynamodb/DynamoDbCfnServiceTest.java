package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.DynamoDbCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** A stack's update of a table against the table and its items themselves. */
class DynamoDbCfnServiceTest {

    private static final Instant CREATED = Instant.parse("2026-03-01T00:00:00Z");
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String RECOVERY = """
            , "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true, "RecoveryPeriodInDays": %d}""";

    private final ManualClock clock = new ManualClock(CREATED);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final DynamoDbService tables = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(), null,
            null, new InMemoryStorage<>(), new InMemoryStorage<>(), regions, null, null, null, MAPPER, 0, 0, 300,
            clock);

    /** No rollback returns the times before recovery was off, or those a shorter period has given up. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void anUpdateThatIsRefusedHasDroppedNoHistory(int days) throws Exception {
        String table = """
                {"TableName": "orders", "BillingMode": "PAY_PER_REQUEST"%s}""";
        tableWithHistory();

        assertRefusedUpdateKeepsTheHistory("AWS::DynamoDB::Table", table.formatted(RECOVERY.formatted(14)),
                table.formatted((days == 0 ? "" : RECOVERY.formatted(days)) + """
                        , "KinesisStreamSpecification": {"StreamArn": "orders-events"}"""),
                "InvalidRequest", "1 validation error detected: Value 'orders-events' at 'streamArn' failed to satisfy "
                        + "constraint: Member must have length greater than or equal to 37");
    }

    @Test
    void aRefusedDisassociationHasDroppedNoHistory() throws Exception {
        String table = """
                {"TableName": "orders", "BillingMode": "PAY_PER_REQUEST", %s}""";
        tableWithHistory();
        tables.applyReplicaUpdates("orders", List.of("us-west-2"), List.of(), REGION);

        assertRefusedUpdateKeepsTheHistory("AWS::DynamoDB::GlobalTable", table.formatted("""
                        "Replicas": [{"Region": "us-east-1"%s}, {"Region": "us-west-2"}]""".formatted(
                        RECOVERY.formatted(14))),
                table.formatted("""
                        "TableType": "Regional", "Replicas": [{"Region": "us-east-1"}]"""),
                "ValidationException", "Cannot disassociate table orders in region us-east-1 because it has "
                        + "disassociate protection enabled. Disable disassociate protection first.");
    }

    private void tableWithHistory() {
        tables.createTable("orders", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), null, null, REGION);
        tables.updateContinuousBackups("orders", true, 14, REGION);
        clock.advance(Duration.ofDays(1));
        tables.putItem("orders", item("deleted"), REGION);
        clock.advance(Duration.ofDays(1));
        tables.deleteItem("orders", item("deleted"), REGION);
        clock.advance(Duration.ofDays(4));
    }

    private void assertRefusedUpdateKeepsTheHistory(String type, String before, String after, String code,
                                                    String message) throws Exception {
        StackResource r = new StackResource();
        r.setLogicalId("Orders");
        r.setResourceType(type);
        r.setPhysicalId("orders");
        r.setAttributes(new HashMap<>());
        DynamoDbCfnProvisioner provisioner = provisioner();
        JsonNode props = MAPPER.readTree(after);
        ProvisionContext ctx = new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "my-stack",
                "orders", event -> { }, MAPPER.readTree(before));

        assertRefused(code, message, () -> provisioner.provision(r, props, ctx));
        tables.putItem("orders", item("new"), REGION);
        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(List.of(item("deleted")), tables.pointInTimeState("orders", REGION, REGION, false,
                CREATED.plus(Duration.ofHours(36))).items());
        assertEquals(14, tables.describeTable("orders", REGION).getPointInTimeRecoveryRecoveryPeriodInDays());
    }

    private DynamoDbCfnProvisioner provisioner() {
        NativeDynamoDbBackend backend = new NativeDynamoDbBackend(null, null, null, tables, null, null, MAPPER);
        return new DynamoDbCfnProvisioner(new DynamoDbFacade(backend, backend, regions), backend,
                mock(ApplicationAutoScalingService.class), null, CfnResourceAccesses.unchecked(),
                mock(CreatedServiceLinkedRoles.class));
    }

    private static JsonNode item(String key) {
        return MAPPER.createObjectNode().set("pk", MAPPER.createObjectNode().put("S", key));
    }
}
