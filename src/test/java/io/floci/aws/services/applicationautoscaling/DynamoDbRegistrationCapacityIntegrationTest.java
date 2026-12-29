package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.testing.DynamoDbCapacityTargetFixture;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(90)
class DynamoDbRegistrationCapacityIntegrationTest extends DynamoDbCapacityTargetFixture {
    private static final Instant DEADLINE = Instant.parse("2099-06-15T10:00:00Z");

    @Inject
    ApplicationAutoScalingService service;

    @ParameterizedTest
    @EnumSource(Target.class)
    void newRegistrationRaisesOnlyTheSelectedCapacityToItsMinimum(Target target) {
        create(target, 3);
        exercise(target, 7, 12, 7, null);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void newRegistrationLowersOnlyTheSelectedCapacityToItsMaximum(Target target) {
        create(target, 19);
        exercise(target, 7, 12, 12, null);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void changedBoundsReconcileCapacityAndPreserveTargetIdentity(Target target) {
        create(target, 5);
        register(target, 2, 20);
        ObjectNode existing = onlyTarget(target);
        exercise(target, 7, 12, 7, existing);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void omittedBoundsReconcileCapacityAboveTheRetainedMaximum(Target target) {
        create(target, 9);
        register(target, 7, 12);
        ObjectNode existing = onlyTarget(target);
        changeCapacity(target, 19);
        exercise(target, null, null, 12, existing);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void omittedBoundsReconcileCapacityBelowTheRetainedMinimum(Target target) {
        create(target, 9);
        register(target, 7, 12);
        ObjectNode existing = onlyTarget(target);
        changeCapacity(target, 3);
        exercise(target, null, null, 7, existing);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void registrationInsideBoundsLeavesTheWholeTableUnchanged(Target target) {
        create(target, 9);
        exercise(target, 7, 12, 9, null);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void scheduledBoundsClampOnlySelectedCapacityAndRetainIdentity(Target target) {
        create(target, 5);
        register(target, 1, 20);
        ObjectNode beforeTarget = onlyTarget(target);
        ObjectNode beforeTable = activeTable();
        scheduleBounds(target, "raise", 7, 12, DEADLINE);
        service.runScheduledActions(DEADLINE);
        ObjectNode expectedTable = beforeTable.deepCopy();
        selectedThroughput(expectedTable, target).put(target.field(), 7);
        assertEquals(stableTable(expectedTable, target), stableTable(activeTable(), target));
        ObjectNode expectedTarget = beforeTarget.deepCopy();
        expectedTarget.put("MinCapacity", 7).put("MaxCapacity", 12);
        assertEquals(expectedTarget, onlyTarget(target));
        scheduleBounds(target, "lower", 2, 4, DEADLINE.plusSeconds(1));
        service.runScheduledActions(DEADLINE.plusSeconds(1));
        selectedThroughput(expectedTable, target).put(target.field(), 4);
        assertEquals(stableTable(expectedTable, target), stableTable(activeTable(), target));
        expectedTarget.put("MinCapacity", 2).put("MaxCapacity", 4);
        assertEquals(expectedTarget, onlyTarget(target));
        service.runScheduledActions(DEADLINE.plusSeconds(2));
        assertEquals(2, activities(target, "Successful"));
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void scheduledFailurePreservesTargetBoundsAndRecordsFailure(Target target) {
        create(target, 5);
        register(target, 1, 20);
        ObjectNode before = onlyTarget(target);
        scheduleBounds(target, "deleted", 7, 12, DEADLINE);
        dynamo.deleteTable(b -> b.tableName(TABLE));
        service.runScheduledActions(DEADLINE);
        assertEquals(before, onlyTarget(target));
        assertThrows(ResourceNotFoundException.class, () -> dynamo.describeTable(b -> b.tableName(TABLE)));
        service.runScheduledActions(DEADLINE.plusSeconds(1));
        assertEquals(1, activities(target, "Failed"));
    }

    private void scheduleBounds(Target target, String name, int min, int max, Instant deadline) {
        scaling.putScheduledAction(request -> request.serviceNamespace("dynamodb")
                .resourceId(target.resource(TABLE)).scalableDimension(target.dimension()).scheduledActionName(name)
                .schedule(ScheduledActionFixtures.schedule(deadline))
                .scalableTargetAction(ScheduledActionFixtures.bounds(min, max)));
    }

    private long activities(Target target, String status) {
        return scaling.describeScalingActivities(request -> request.serviceNamespace("dynamodb")
                .resourceId(target.resource(TABLE)).scalableDimension(target.dimension())).scalingActivities().stream()
                .filter(activity -> status.equals(activity.statusCodeAsString())).count();
    }

    /** Registers {@code target} and checks that nothing but the bounds given and the one capacity changes. */
    private void exercise(Target target, Integer minimum, Integer maximum, int expectedCapacity,
                          ObjectNode previousTarget) {
        ObjectNode before = activeTable();
        assertEquals(previousTarget == null ? List.of() : List.of(previousTarget), targets());

        String arn = register(target, minimum, maximum);

        ObjectNode after = activeTable();
        ObjectNode expected = before.deepCopy();
        selectedThroughput(expected, target).put(target.field(), expectedCapacity);
        if (capacity(before, target) == expectedCapacity) {
            assertEquals(expected, after);
        } else {
            assertEquals(stableTable(expected, target), stableTable(after, target));
        }
        ObjectNode actual = onlyTarget(target);
        assertEquals(arn, actual.path("ScalableTargetARN").asString());
        assertEquals("dynamodb", actual.path("ServiceNamespace").asString());
        assertFalse(actual.path("RoleARN").asString().isEmpty());
        assertTrue(actual.hasNonNull("CreationTime"));
        ObjectNode expectedTarget = (previousTarget == null ? actual : previousTarget).deepCopy();
        if (minimum != null) {
            expectedTarget.put("MinCapacity", minimum).put("MaxCapacity", maximum);
        }
        assertEquals(expectedTarget, actual);
    }

    private String register(Target target, Integer minimum, Integer maximum) {
        String arn = scaling.registerScalableTarget(request -> request.serviceNamespace("dynamodb")
                .resourceId(target.resource(TABLE)).scalableDimension(target.dimension())
                .minCapacity(minimum).maxCapacity(maximum)).scalableTargetARN();
        assertFalse(arn.isEmpty());
        return arn;
    }

    private ObjectNode onlyTarget(Target target) {
        List<ObjectNode> all = targets();
        assertEquals(1, all.size());
        assertEquals(target.resource(TABLE), all.getFirst().path("ResourceId").asString());
        assertEquals(target.dimension(), all.getFirst().path("ScalableDimension").asString());
        return all.getFirst();
    }
}
