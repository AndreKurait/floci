package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.testing.DynamoDbCapacityTargetFixture;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.applicationautoscaling.model.RegisterScalableTargetRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.RegisterScalableTargetResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableDimension;
import software.amazon.awssdk.services.applicationautoscaling.model.ServiceNamespace;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@Timeout(90)
class DynamoDbRegistrationCapacityIntegrationTest extends DynamoDbCapacityTargetFixture {
    private static final Logger LOG = Logger.getLogger(DynamoDbRegistrationCapacityIntegrationTest.class);

    @Inject
    ApplicationAutoScalingService service;

    DynamoDbRegistrationCapacityIntegrationTest() {
        super("ddb-registration-", "DDB_REGISTRATION", true);
    }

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
        Instant deadline = Instant.parse("2099-06-15T10:00:00Z");
        scheduleBounds(target, "raise", 7, 12, deadline);
        service.runScheduledActions(deadline);
        ObjectNode expectedTable = beforeTable.deepCopy();
        selectedThroughput(expectedTable, target).put(target.field(), 7);
        assertEquals(stableTable(expectedTable, target), stableTable(activeTable(), target));
        ObjectNode expectedTarget = beforeTarget.deepCopy();
        expectedTarget.put("MinCapacity", 7).put("MaxCapacity", 12);
        assertEquals(expectedTarget, onlyTarget(target));
        scheduleBounds(target, "lower", 2, 4, deadline.plusSeconds(1));
        service.runScheduledActions(deadline.plusSeconds(1));
        selectedThroughput(expectedTable, target).put(target.field(), 4);
        assertEquals(stableTable(expectedTable, target), stableTable(activeTable(), target));
        expectedTarget.put("MinCapacity", 2).put("MaxCapacity", 4);
        assertEquals(expectedTarget, onlyTarget(target));
        service.runScheduledActions(deadline.plusSeconds(2));
        assertEquals(2, scaling.describeScalingActivities(b -> b.serviceNamespace("dynamodb")
                .resourceId(target.resource(table)).scalableDimension(target.dimension()))
                .scalingActivities().stream().filter(a -> "Successful".equals(a.statusCodeAsString())).count());
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void scheduledFailurePreservesTargetBoundsAndRecordsFailure(Target target) {
        create(target, 5);
        register(target, 1, 20);
        ObjectNode before = onlyTarget(target);
        Instant deadline = Instant.parse("2099-06-15T10:00:00Z");
        scheduleBounds(target, "deleted", 7, 12, deadline);
        dynamo.deleteTable(b -> b.tableName(table));
        service.runScheduledActions(deadline);
        assertEquals(before, onlyTarget(target));
        assertThrows(ResourceNotFoundException.class, () -> dynamo.describeTable(b -> b.tableName(table)));
        service.runScheduledActions(deadline.plusSeconds(1));
        assertEquals(1, scaling.describeScalingActivities(b -> b.serviceNamespace("dynamodb")
                .resourceId(target.resource(table)).scalableDimension(target.dimension()))
                .scalingActivities().stream().filter(a -> "Failed".equals(a.statusCodeAsString())).count());
    }

    private void scheduleBounds(Target target, String name, int min, int max, Instant deadline) {
        assertEquals(200, scaling.putScheduledAction(b -> b.serviceNamespace("dynamodb")
                .resourceId(target.resource(table)).scalableDimension(target.dimension()).scheduledActionName(name)
                .schedule(ScheduledActionFixtures.schedule(deadline))
                .scalableTargetAction(ScheduledActionFixtures.bounds(min, max))).sdkHttpResponse().statusCode());
    }

    private void exercise(Target target, Integer minimum, Integer maximum, long expectedCapacity,
                          ObjectNode previousTarget) {
        ObjectNode before = activeTable();
        Map<String, ObjectNode> targetsBefore = targets();
        String arn = register(target, minimum, maximum);
        ObjectNode after = activeTable();
        Map<String, ObjectNode> targetsAfter = targets();
        ObjectNode expected = (ObjectNode) before.deepCopy();
        selectedThroughput(expected, target).put(target.field(), Math.toIntExact(expectedCapacity));
        boolean unchanged = selectedThroughput(before, target).path(target.field()).asLong() == expectedCapacity;
        LOG.infov("DDB_REGISTRATION_CASE marker={0} dimension={1} minimum={2} maximum={3} expected={4}"
                        + " before={5} after={6} targetsBefore={7} targetsAfter={8}",
                marker, target.dimension(), minimum, maximum, expectedCapacity,
                before, after, targetsBefore, targetsAfter);
        assertAll("The selected capacity changes while complete table and target identities are preserved",
                () -> assertEquals(expectedCapacity, selectedThroughput(after, target).path(target.field()).asLong()),
                () -> assertEquals(unchanged ? expected : stableTable(expected, target),
                        unchanged ? after : stableTable(after, target)),
                () -> {
                    assertEquals(1, targetsAfter.size());
                    ObjectNode actual = targetsAfter.get(target.resource(table) + "|" + target.dimension());
                    assertNotNull(actual);
                    assertEquals(arn, actual.path("ScalableTargetARN").asText());
                    assertEquals(target.resource(table), actual.path("ResourceId").asText());
                    assertEquals(target.dimension(), actual.path("ScalableDimension").asText());
                    assertEquals("dynamodb", actual.path("ServiceNamespace").asText());
                    assertFalse(actual.path("RoleARN").asText().isEmpty());
                    assertTrue(actual.hasNonNull("CreationTime"));
                    if (previousTarget == null) {
                        assertEquals(Map.of(), targetsBefore);
                        assertEquals(minimum.intValue(), actual.path("MinCapacity").asInt());
                        assertEquals(maximum.intValue(), actual.path("MaxCapacity").asInt());
                    } else {
                        assertEquals(Map.of(target.resource(table) + "|" + target.dimension(), previousTarget),
                                targetsBefore);
                        ObjectNode expectedTarget = (ObjectNode) previousTarget.deepCopy();
                        if (minimum != null) {
                            expectedTarget.put("MinCapacity", minimum);
                        }
                        if (maximum != null) {
                            expectedTarget.put("MaxCapacity", maximum);
                        }
                        assertEquals(expectedTarget, actual);
                    }
                });
    }

    private String register(Target target, Integer minimum, Integer maximum) {
        reservedTargets.add(target);
        LOG.infov("DDB_REGISTRATION_TARGET_RESERVED marker={0} resource={1} dimension={2}",
                marker, target.resource(table), target.dimension());
        RegisterScalableTargetResponse response = scaling.registerScalableTarget(RegisterScalableTargetRequest.builder()
                .serviceNamespace(ServiceNamespace.DYNAMODB).resourceId(target.resource(table))
                .scalableDimension(ScalableDimension.fromValue(target.dimension()))
                .minCapacity(minimum).maxCapacity(maximum).build());
        assertEquals(200, response.sdkHttpResponse().statusCode());
        assertNotNull(response.scalableTargetARN());
        assertFalse(response.scalableTargetARN().isEmpty());
        return response.scalableTargetARN();
    }

    private ObjectNode onlyTarget(Target target) {
        Map<String, ObjectNode> all = targets();
        assertEquals(1, all.size());
        ObjectNode result = all.get(target.resource(table) + "|" + target.dimension());
        assertNotNull(result);
        return result.deepCopy();
    }
}
