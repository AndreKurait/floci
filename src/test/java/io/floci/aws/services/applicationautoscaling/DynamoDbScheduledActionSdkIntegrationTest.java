package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ObjectNotFoundException;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingActivity;
import software.amazon.awssdk.services.applicationautoscaling.model.ScheduledAction;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.applicationautoscaling.ScheduledActionFixtures.schedule;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@Timeout(90)
class DynamoDbScheduledActionSdkIntegrationTest {
    private static final String ACCOUNT = "731000000291";
    private static final String OTHER = "731000000292";
    private static final String INDEX = "selected";
    private static final String READ = "dynamodb:table:ReadCapacityUnits";

    @Inject
    ApplicationAutoScalingService service;

    @Inject
    ApplicationAutoScalingScheduledActionScheduler scheduler;

    @BeforeEach
    void pauseTimer() {
        scheduler.beforeReset();
    }

    @AfterEach
    void resumeTimer() {
        scheduler.afterReset();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "dynamodb:table:ReadCapacityUnits", "dynamodb:table:WriteCapacityUnits",
            "dynamodb:index:ReadCapacityUnits", "dynamodb:index:WriteCapacityUnits"
    })
    void dueActionsClampOnlyTheirOwnedDimensionAndCanBeExplicitlyRearmed(String dimension) {
        try (Owned owned = new Owned()) {
            Scope primary = owned.create(ACCOUNT, Region.US_EAST_1, 3);
            Scope foreign = owned.create(OTHER, Region.US_EAST_1, 33);
            Scope elsewhere = owned.create(ACCOUNT, Region.US_WEST_2, 43);
            primary.register(dimension, false);
            ScalableTarget originalTarget = primary.target();
            Instant deadline = Instant.now().plusSeconds(60);
            ScheduledAction originalAction = primary.put("clamp", deadline, 8, 9);

            service.runScheduledActions(deadline.minusSeconds(1));
            assertEquals(List.of(3L, 4L, 5L, 6L), primary.capacities());
            assertTrue(primary.activities().isEmpty());

            service.runScheduledActions(deadline);
            primary.assertBounds(8, 9);
            primary.assertCapacity(dimension, 8);
            assertEquals(List.of(33L, 34L, 35L, 36L), foreign.capacities());
            assertEquals(List.of(43L, 44L, 45L, 46L), elsewhere.capacities());
            assertEquals("Successful", primary.activities().getFirst().statusCodeAsString());
            service.runScheduledActions(deadline.plusSeconds(1));
            assertEquals(1, primary.activities().size());

            Instant next = deadline.plusSeconds(60);
            primary.put("clamp", next, 1, 4);
            service.runScheduledActions(next);
            primary.assertBounds(1, 4);
            primary.assertCapacity(dimension, 4);
            assertEquals(2, primary.activities().size());
            assertEquals(originalTarget.scalableTargetARN(), primary.target().scalableTargetARN());
            assertEquals(originalTarget.creationTime(), primary.target().creationTime());
            assertEquals(Map.of("case", "scheduled"), primary.scaling.listTagsForResource(
                    b -> b.resourceARN(originalTarget.scalableTargetARN())).tags());
            ScheduledAction current = primary.actions().getFirst();
            assertEquals(originalAction.scheduledActionARN(), current.scheduledActionARN());
            assertEquals(originalAction.creationTime(), current.creationTime());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-table", "on-demand", "zero-minimum"})
    void refusedExecutionLeavesThePreviouslyPublishedTargetBounds(String failure) {
        try (Owned owned = new Owned()) {
            Scope primary = owned.create(ACCOUNT, Region.US_EAST_1, 3);
            primary.register(READ, false);
            Instant deadline = Instant.now().plusSeconds(60);
            primary.put("refused", deadline, "zero-minimum".equals(failure) ? 0 : 8, 9);
            if ("missing-table".equals(failure)) {
                primary.dynamo.deleteTable(b -> b.tableName(owned.table));
            } else if ("on-demand".equals(failure)) {
                primary.dynamo.updateTable(b -> b.tableName(owned.table).billingMode("PAY_PER_REQUEST"));
            }

            service.runScheduledActions(deadline);

            primary.assertBounds(1, 20);
            assertEquals(1, primary.activities().size());
            assertEquals("Failed", primary.activities().getFirst().statusCodeAsString());
            assertNotNull(primary.activities().getFirst().statusMessage());
            if ("zero-minimum".equals(failure)) {
                assertEquals(List.of(3L, 4L, 5L, 6L), primary.capacities());
            }
            service.runScheduledActions(deadline.plusSeconds(1));
            assertEquals(1, primary.activities().size());
        }
    }

    @Test
    void resumingDoesNotReplayAnOccurrenceMissedWhileSuspended() {
        try (Owned owned = new Owned()) {
            Scope primary = owned.create(ACCOUNT, Region.US_EAST_1, 3);
            primary.register(READ, true);
            Instant missed = Instant.now().minusSeconds(2);
            RequestScopes.runAs(ACCOUNT, Region.US_EAST_1.id(), () ->
                    service.putScheduledAction("dynamodb", primary.resource, READ, "missed",
                            schedule(missed), true, 8, 9, "UTC", Region.US_EAST_1.id(),
                            missed.minusSeconds(1)));
            primary.scaling.registerScalableTarget(b -> b.serviceNamespace("dynamodb")
                    .resourceId(primary.resource).scalableDimension(READ)
                    .suspendedState(v -> v.scheduledScalingSuspended(false)));

            service.runScheduledActions(Instant.now().plusSeconds(1));

            primary.assertBounds(1, 20);
            assertEquals(List.of(3L, 4L, 5L, 6L), primary.capacities());
            assertTrue(primary.activities().isEmpty());
            Instant future = Instant.now().plusSeconds(60);
            primary.put("missed", future, 8, 9);
            service.runScheduledActions(future);
            primary.assertBounds(8, 9);
            primary.assertCapacity(READ, 8);
            assertEquals("Successful", primary.activities().getFirst().statusCodeAsString());
        }
    }

    private static final class Owned implements AutoCloseable {
        private final String table = "scheduled-" + UUID.randomUUID().toString().substring(0, 8);
        private final List<Scope> scopes = new ArrayList<>();

        private Scope create(String account, Region region, long initial) {
            Scope scope = new Scope(table, account, region);
            scopes.add(scope);
            scope.create(initial);
            return scope;
        }

        @Override
        public void close() {
            for (int i = scopes.size() - 1; i >= 0; i--) {
                scopes.get(i).close();
            }
        }
    }

    private static final class Scope implements AutoCloseable {
        private final String table;
        private final DynamoDbClient dynamo;
        private final ApplicationAutoScalingClient scaling;
        private String dimension;
        private String resource;

        private Scope(String table, String account, Region region) {
            this.table = table;
            dynamo = AwsTestClients.create(DynamoDbClient.builder(), account, region);
            scaling = AwsTestClients.create(ApplicationAutoScalingClient.builder(), account, region);
        }

        private void create(long initial) {
            dynamo.createTable(b -> b.tableName(table)
                    .attributeDefinitions(a -> a.attributeName("id").attributeType("S"))
                    .keySchema(k -> k.attributeName("id").keyType("HASH"))
                    .provisionedThroughput(t -> t.readCapacityUnits(initial).writeCapacityUnits(initial + 1))
                    .globalSecondaryIndexes(g -> g.indexName(INDEX)
                            .keySchema(k -> k.attributeName("id").keyType("HASH"))
                            .projection(p -> p.projectionType("ALL"))
                            .provisionedThroughput(t -> t.readCapacityUnits(initial + 2).writeCapacityUnits(initial + 3))));
        }

        private void register(String dimension, boolean suspended) {
            this.dimension = dimension;
            resource = "table/" + table + (dimension.startsWith("dynamodb:index:") ? "/index/" + INDEX : "");
            scaling.registerScalableTarget(b -> b.serviceNamespace("dynamodb").resourceId(resource)
                    .scalableDimension(dimension).minCapacity(1).maxCapacity(20)
                    .tags(Map.of("case", "scheduled"))
                    .suspendedState(v -> v.scheduledScalingSuspended(suspended)));
        }

        private ScheduledAction put(String name, Instant deadline, int min, int max) {
            scaling.putScheduledAction(b -> b.serviceNamespace("dynamodb").resourceId(resource)
                    .scalableDimension(dimension).scheduledActionName(name).schedule(schedule(deadline))
                    .scalableTargetAction(v -> v.minCapacity(min).maxCapacity(max)));
            return actions().stream().filter(a -> name.equals(a.scheduledActionName())).findFirst().orElseThrow();
        }

        private List<ScheduledAction> actions() {
            return scaling.describeScheduledActions(b -> b.serviceNamespace("dynamodb")
                    .resourceId(resource).scalableDimension(dimension)).scheduledActions();
        }

        private ScalableTarget target() {
            return scaling.describeScalableTargets(b -> b.serviceNamespace("dynamodb")
                    .resourceIds(resource).scalableDimension(dimension)).scalableTargets().getFirst();
        }

        private List<ScalingActivity> activities() {
            return scaling.describeScalingActivities(b -> b.serviceNamespace("dynamodb")
                    .resourceId(resource).scalableDimension(dimension)).scalingActivities();
        }

        private List<Long> capacities() {
            TableDescription t = dynamo.describeTable(b -> b.tableName(table)).table();
            return List.of(t.provisionedThroughput().readCapacityUnits(), t.provisionedThroughput().writeCapacityUnits(),
                    t.globalSecondaryIndexes().getFirst().provisionedThroughput().readCapacityUnits(),
                    t.globalSecondaryIndexes().getFirst().provisionedThroughput().writeCapacityUnits());
        }

        private void assertBounds(int min, int max) {
            assertEquals(min, target().minCapacity());
            assertEquals(max, target().maxCapacity());
        }

        private void assertCapacity(String dimension, long desired) {
            List<Long> expected = new ArrayList<>(List.of(3L, 4L, 5L, 6L));
            int index = (dimension.startsWith("dynamodb:index:") ? 2 : 0)
                    + (dimension.endsWith("WriteCapacityUnits") ? 1 : 0);
            expected.set(index, desired);
            assertEquals(expected, capacities());
        }

        @Override
        public void close() {
            try {
                if (dimension != null) {
                    try {
                        scaling.deregisterScalableTarget(b -> b.serviceNamespace("dynamodb")
                                .resourceId(resource).scalableDimension(dimension));
                    } catch (ObjectNotFoundException alreadyGone) {
                        // A failed setup can leave no target.
                    }
                }
                try {
                    dynamo.deleteTable(b -> b.tableName(table));
                } catch (ResourceNotFoundException alreadyGone) {
                    // The refusal case deliberately removes this table.
                }
            } finally {
                scaling.close();
                dynamo.close();
            }
        }
    }
}
