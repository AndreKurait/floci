package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.DynamoDbCapacityTargetFixture;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingActivity;
import software.amazon.awssdk.services.applicationautoscaling.model.ScheduledAction;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexDescription;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.applicationautoscaling.ScheduledActionFixtures.schedule;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Scheduled actions that change the provisioned capacity of a DynamoDB table or index. */
@QuarkusTest
@Timeout(90)
class DynamoDbScheduledActionSdkIntegrationTest extends DynamoDbCapacityTargetFixture {

    @RegisterExtension
    final TestAccount other = new TestAccount();

    @Inject
    ApplicationAutoScalingService service;

    @Inject
    ApplicationAutoScalingScheduledActionScheduler scheduler;

    private Target target = Target.TABLE_READ;

    @BeforeEach
    void pauseTimer() {
        scheduler.beforeReset();
    }

    @AfterEach
    void resumeTimer() {
        scheduler.afterReset();
    }

    @ParameterizedTest
    @EnumSource
    void dueActionsClampOnlyTheirOwnedDimensionAndCanBeExplicitlyRearmed(Target dimension) {
        target = dimension;
        DynamoDbClient foreign = other.client(DynamoDbClient.builder());
        DynamoDbClient elsewhere = account.client(DynamoDbClient.builder(), Region.US_WEST_2);
        for (DynamoDbClient client : List.of(dynamo, foreign, elsewhere)) {
            create(client, target, 3);
        }
        List<Long> initial = capacities(dynamo);
        register(false);
        ScalableTarget original = scalableTarget();
        Instant deadline = Instant.now().plusSeconds(60);
        ScheduledAction action = put("clamp", deadline, 8, 9);

        service.runScheduledActions(deadline.minusSeconds(1));
        assertEquals(initial, capacities(dynamo));
        assertEquals(List.of(), activities());

        service.runScheduledActions(deadline);
        assertBounds(8, 9);
        assertCapacity(initial, 8);
        assertEquals(initial, capacities(foreign));
        assertEquals(initial, capacities(elsewhere));
        assertEquals(List.of("Successful"), activities());
        service.runScheduledActions(deadline.plusSeconds(1));
        assertEquals(1, activities().size());

        Instant next = deadline.plusSeconds(60);
        put("clamp", next, 1, 4);
        service.runScheduledActions(next);
        assertBounds(1, 4);
        assertCapacity(initial, 4);
        assertEquals(2, activities().size());
        assertEquals(original.scalableTargetARN(), scalableTarget().scalableTargetARN());
        assertEquals(original.creationTime(), scalableTarget().creationTime());
        assertEquals(Map.of("case", "scheduled"),
                scaling.listTagsForResource(r -> r.resourceARN(original.scalableTargetARN())).tags());
        assertEquals(action.scheduledActionARN(), scheduledAction().scheduledActionARN());
        assertEquals(action.creationTime(), scheduledAction().creationTime());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-table", "on-demand", "zero-minimum"})
    void refusedExecutionLeavesThePreviouslyPublishedTargetBounds(String failure) {
        create(target, 3);
        List<Long> initial = capacities(dynamo);
        register(false);
        Instant deadline = Instant.now().plusSeconds(60);
        put("refused", deadline, "zero-minimum".equals(failure) ? 0 : 8, 9);
        if ("missing-table".equals(failure)) {
            dynamo.deleteTable(r -> r.tableName(TABLE));
        } else if ("on-demand".equals(failure)) {
            dynamo.updateTable(r -> r.tableName(TABLE).billingMode("PAY_PER_REQUEST"));
        }

        service.runScheduledActions(deadline);

        assertBounds(1, 20);
        assertEquals(List.of("Failed"), activities());
        assertNotNull(describeActivities().getFirst().statusMessage());
        if ("zero-minimum".equals(failure)) {
            assertEquals(initial, capacities(dynamo));
        }
        service.runScheduledActions(deadline.plusSeconds(1));
        assertEquals(1, activities().size());
    }

    @Test
    void resumingDoesNotReplayAnOccurrenceMissedWhileSuspended() {
        create(target, 3);
        List<Long> initial = capacities(dynamo);
        register(true);
        Instant missed = Instant.now().minusSeconds(2);
        String region = Region.US_EAST_1.id();
        RequestScopes.runAs(account.id(), region, () -> service.putScheduledAction("dynamodb", target.resource(TABLE),
                target.dimension(), "missed", schedule(missed), true, 8, 9, "UTC", region, missed.minusSeconds(1)));
        scaling.registerScalableTarget(r -> r.serviceNamespace("dynamodb").resourceId(target.resource(TABLE))
                .scalableDimension(target.dimension()).suspendedState(state -> state.scheduledScalingSuspended(false)));

        service.runScheduledActions(Instant.now().plusSeconds(1));

        assertBounds(1, 20);
        assertEquals(initial, capacities(dynamo));
        assertEquals(List.of(), activities());
        Instant future = Instant.now().plusSeconds(60);
        put("missed", future, 8, 9);
        service.runScheduledActions(future);
        assertBounds(8, 9);
        assertCapacity(initial, 8);
        assertEquals(List.of("Successful"), activities());
    }

    private void register(boolean suspended) {
        scaling.registerScalableTarget(r -> r.serviceNamespace("dynamodb").resourceId(target.resource(TABLE))
                .scalableDimension(target.dimension()).minCapacity(1).maxCapacity(20).tags(Map.of("case", "scheduled"))
                .suspendedState(state -> state.scheduledScalingSuspended(suspended)));
    }

    private ScheduledAction put(String name, Instant deadline, int min, int max) {
        scaling.putScheduledAction(r -> r.serviceNamespace("dynamodb").resourceId(target.resource(TABLE))
                .scalableDimension(target.dimension()).scheduledActionName(name).schedule(schedule(deadline))
                .scalableTargetAction(action -> action.minCapacity(min).maxCapacity(max)));
        assertEquals(name, scheduledAction().scheduledActionName());
        return scheduledAction();
    }

    private ScheduledAction scheduledAction() {
        return scaling.describeScheduledActions(r -> r.serviceNamespace("dynamodb")).scheduledActions().getFirst();
    }

    private ScalableTarget scalableTarget() {
        return scaling.describeScalableTargets(r -> r.serviceNamespace("dynamodb")).scalableTargets().getFirst();
    }

    private List<ScalingActivity> describeActivities() {
        return scaling.describeScalingActivities(r -> r.serviceNamespace("dynamodb")).scalingActivities();
    }

    /** The status of each scaling activity, the newest first. */
    private List<String> activities() {
        return describeActivities().stream().map(ScalingActivity::statusCodeAsString).toList();
    }

    private void assertBounds(int min, int max) {
        assertEquals(List.of(min, max), List.of(scalableTarget().minCapacity(), scalableTarget().maxCapacity()));
    }

    /** The target has {@code capacity}, and every other dimension of the table what it had. */
    private void assertCapacity(List<Long> initial, long capacity) {
        List<Long> expected = new ArrayList<>(initial);
        expected.set(target.ordinal(), capacity);
        assertEquals(expected, capacities(dynamo));
    }

    /** The table's capacities: those of each {@link Target} in order, then the sibling index's. */
    private static List<Long> capacities(DynamoDbClient client) {
        TableDescription table = client.describeTable(r -> r.tableName(TABLE)).table();
        return Stream.concat(Stream.of(table.provisionedThroughput()), table.globalSecondaryIndexes().stream()
                        .map(GlobalSecondaryIndexDescription::provisionedThroughput))
                .flatMap(throughput -> Stream.of(throughput.readCapacityUnits(), throughput.writeCapacityUnits()))
                .toList();
    }
}
