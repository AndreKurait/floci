package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.PolicyWorkloadClockProfile;
import io.floci.aws.testing.PolicyWorkloadTimeline;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScalingPolicyRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScalingPolicyResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingActivity;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.applicationautoscaling.model.TargetTrackingScalingPolicyConfiguration;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputDescription;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which scaling policies a table takes, on a target of a fixed capacity so that none of them scales:
 * for the write dimension and, in the {@code READ_} cases, the read dimension.
 */
@QuarkusTest
@TestProfile(PolicyWorkloadClockProfile.class)
@Timeout(120)
class DynamoDbPolicyAdmissionContractIntegrationTest {
    @RegisterExtension
    final DynamoDbOwnedScope scope = new DynamoDbOwnedScope("policy-admission-");

    @Inject
    PolicyWorkloadTimeline timeline;

    @Inject
    BeanManager beans;

    /**
     * A refusal retains every definition. An admission leaves exactly the owned policy with its four
     * managed alarms: the same ones when nothing changed, others under the same policy when something
     * did. Neither changes capacity, starts a scaling activity or writes data, metrics or alarm state.
     */
    @ParameterizedTest
    @EnumSource(AdmissionCase.class)
    void policyAdmissionPreservesRefusedStateAndDistinguishesNoOpFromChangedConfiguration(AdmissionCase test) {
        scope.createTable(1L, timeline, beans);
        scope.registerTarget("table/" + scope.table,
                "dynamodb:table:" + (test.read() ? "Read" : "Write") + "CapacityUnits", 1);
        PutScalingPolicyResponse seeded = test.seeded() ? scope.scaling.putScalingPolicy(seed(test)) : null;
        Snapshot before = snapshot();
        assertEquals(seeded == null ? 0 : 1, before.policies().size());
        if (test.error != null) {
            AwsSdkErrors.assertAwsError(test.error, 400, test.message(),
                    () -> scope.scaling.putScalingPolicy(attempted(test)));
            assertEquals(before, snapshot(), "Every captured SDK resource definition is retained");
        } else {
            PutScalingPolicyResponse admitted = scope.scaling.putScalingPolicy(attempted(test));
            Snapshot after = snapshot();
            assertEquals(before.table(), after.table(), "Complete SDK table metadata is unchanged");
            assertEquals(before.targets(), after.targets());
            assertAdmitted(test, seeded == null ? admitted : seeded, after);
            if (test.unchanged) {
                assertEquals(before, after, "An unchanged update preserves complete definitions");
            } else if (seeded != null) {
                assertEquals(before.policies().getFirst().creationTime(), after.policies().getFirst().creationTime());
                assertTrue(Collections.disjoint(alarmNames(before), alarmNames(after)),
                        "Changed configuration replaces prior alarm names");
            }
        }
        Snapshot end = snapshot();
        assertEquals(List.of(), end.activities(), "Fixed-capacity admission is not scaling");
        ProvisionedThroughputDescription units = end.table().provisionedThroughput();
        assertEquals(List.of(1L, 1L), List.of(units.readCapacityUnits(), units.writeCapacityUnits()));
        assertEquals(1, end.table().globalSecondaryIndexes().size());
        units = end.table().globalSecondaryIndexes().getFirst().provisionedThroughput();
        assertEquals(List.of(1L, 1L), List.of(units.readCapacityUnits(), units.writeCapacityUnits()));
        assertTrue(Collections.disjoint(scope.wire.operations(), Set.of("PutItem", "UpdateItem",
                "PutMetricData", "SetAlarmState", "UpdateTable")));
        if (test.partial()) {
            assertEquals(seed(test).targetTrackingScalingPolicyConfiguration(), before.policies().getFirst()
                    .targetTrackingScalingPolicyConfiguration(), "Explicit prior optional settings");
            assertEquals(3, before.alarms().size(), "Disabled scale-in omits consumed low");
            assertTrue(before.alarms().stream().noneMatch(alarm ->
                    "ConsumedWriteCapacityUnits".equals(alarm.metricName())
                            && "LessThanThreshold".equals(alarm.comparisonOperatorAsString())));
        }
    }

    private void assertAdmitted(AdmissionCase test, PutScalingPolicyResponse created, Snapshot after) {
        assertEquals(1, after.policies().size());
        ScalingPolicy policy = after.policies().getFirst();
        assertEquals(created.policyARN(), policy.policyARN());
        assertTrue(policy.policyARN().contains(":" + scope.account + ":scalingPolicy:"));
        assertEquals(scope.policyName, policy.policyName());
        assertEquals(scope.resource, policy.resourceId());
        assertEquals(scope.dimension, policy.scalableDimensionAsString());
        assertEquals("TargetTrackingScaling", policy.policyTypeAsString());
        TargetTrackingScalingPolicyConfiguration.Builder expected = TargetTrackingScalingPolicyConfiguration.builder()
                .targetValue(test.expected)
                .predefinedMetricSpecification(metric -> metric.predefinedMetricType(scope.metricType()));
        test.optionalSettings(expected);
        assertEquals(expected.build(), policy.targetTrackingScalingPolicyConfiguration(),
                "Complete resolved configuration");
        scope.assertManagedAlarms(policy, after.alarms(), test.expected, 1);
    }

    private static Set<String> alarmNames(Snapshot state) {
        return state.alarms().stream().map(MetricAlarm::alarmName).collect(Collectors.toSet());
    }

    /** The policy a case finds, a {@code PARTIAL_} one with every optional setting. */
    private PutScalingPolicyRequest seed(AdmissionCase test) {
        PutScalingPolicyRequest seed = scope.targetTracking(50.0);
        return test.partial() ? seed.toBuilder().targetTrackingScalingPolicyConfiguration(
                seed.targetTrackingScalingPolicyConfiguration().toBuilder()
                        .scaleInCooldown(7).scaleOutCooldown(11).disableScaleIn(true).build()).build() : seed;
    }

    private PutScalingPolicyRequest attempted(AdmissionCase test) {
        TargetTrackingScalingPolicyConfiguration.Builder configuration =
                TargetTrackingScalingPolicyConfiguration.builder().targetValue(test.value);
        switch (test) {
            case CREATE_CUSTOMIZED, UPDATE_CUSTOMIZED -> configuration.customizedMetricSpecification(metric -> metric
                    .namespace("Floci/Parity").metricName("Capacity").statistic("Sum").unit("Count"));
            case CREATE_MISMATCH, UPDATE_MISMATCH -> configuration.predefinedMetricSpecification(metric -> metric
                    .predefinedMetricType("DynamoDBReadCapacityUtilization"));
            case CREATE_MISSING_SPEC, UPDATE_MISSING_SPEC, PARTIAL_TARGET_ONLY_CHANGE, PARTIAL_TARGET_ONLY_UNCHANGED,
                    PARTIAL_CLEAR_IN, PARTIAL_CLEAR_OUT, PARTIAL_ENABLE_IN, PARTIAL_CLEAR_ALL ->
                    test.optionalSettings(configuration);
            default -> configuration.predefinedMetricSpecification(metric -> metric
                    .predefinedMetricType(scope.metricType()));
        }
        boolean configured = test.value != null || test.name().endsWith("_MISSING_TARGET");
        PutScalingPolicyRequest.Builder request = scope.targetTracking(50.0).toBuilder().policyType(test.type)
                .targetTrackingScalingPolicyConfiguration(configured ? configuration.build() : null);
        if ("StepScaling".equals(test.type)) {
            request.stepScalingPolicyConfiguration(step -> step.adjustmentType("ChangeInCapacity")
                    .cooldown(0).metricAggregationType("Average")
                    .stepAdjustments(adjustment -> adjustment.metricIntervalLowerBound(0.0).scalingAdjustment(1)));
        }
        if ("PredictiveScaling".equals(test.type)) {
            request.predictiveScalingPolicyConfiguration(predictive -> predictive.mode("ForecastOnly")
                    .metricSpecifications(metric -> metric.targetValue(50.0).predefinedMetricPairSpecification(
                            pair -> pair.predefinedMetricType("ECSServiceCPUUtilization"))));
        }
        return request.build();
    }

    private Snapshot snapshot() {
        return new Snapshot(scope.describe(), scope.targets(), scope.policies(), scope.activities(), scope.alarms());
    }

    private record Snapshot(TableDescription table, List<ScalableTarget> targets, List<ScalingPolicy> policies,
                            List<ScalingActivity> activities, List<MetricAlarm> alarms) {}

    /** What each case sends, and the refusal it gets or the target value the policy has then. */
    enum AdmissionCase {
        CREATE_OMITTED_TYPE(null, 50.0, "ValidationException", 0, false),
        CREATE_STEP("StepScaling", null, "AccessDeniedException", 0, false),
        CREATE_PREDICTIVE("PredictiveScaling", null, "AccessDeniedException", 0, false),
        UPDATE_STEP("StepScaling", null, "AccessDeniedException", 0, false),
        UPDATE_PREDICTIVE("PredictiveScaling", null, "AccessDeniedException", 0, false),
        UPDATE_OMITTED_TYPE(null, 60.0, null, 60, false),
        UPDATE_19_99("TargetTrackingScaling", 19.99, null, 19.99, false),
        UPDATE_20("TargetTrackingScaling", 20.0, null, 20, false),
        UPDATE_90("TargetTrackingScaling", 90.0, null, 90, false),
        UPDATE_90_01("TargetTrackingScaling", 90.01, "ValidationException", 0, false),
        CREATE_19_99("TargetTrackingScaling", 19.99, null, 19.99, false),
        CREATE_90_01("TargetTrackingScaling", 90.01, "ValidationException", 0, false),
        UPDATE_NO_OP("TargetTrackingScaling", 50.0, null, 50, true),
        UPDATE_EXPLICIT_TYPE_OMITTED_CONFIG("TargetTrackingScaling", null, null, 50, true),
        UPDATE_OMITTED_TYPE_AND_CONFIG(null, null, null, 50, true),
        UPDATE_9_99("TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        UPDATE_10("TargetTrackingScaling", 10.0, null, 10, false),
        UPDATE_25("TargetTrackingScaling", 25.0, null, 25, false),
        UPDATE_25_01("TargetTrackingScaling", 25.01, null, 25.01, false),
        CREATE_9_99("TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        CREATE_10("TargetTrackingScaling", 10.0, null, 10, false),
        READ_CREATE_9_99("TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        READ_CREATE_10("TargetTrackingScaling", 10.0, null, 10, false),
        READ_CREATE_90("TargetTrackingScaling", 90.0, null, 90, false),
        READ_CREATE_90_01("TargetTrackingScaling", 90.01, "ValidationException", 0, false),
        READ_UPDATE_9_99("TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        READ_UPDATE_10("TargetTrackingScaling", 10.0, null, 10, false),
        READ_UPDATE_90("TargetTrackingScaling", 90.0, null, 90, false),
        READ_UPDATE_90_01("TargetTrackingScaling", 90.01, "ValidationException", 0, false),
        CREATE_MISSING_CONFIG("TargetTrackingScaling", null, "ValidationException", 0, false),
        UPDATE_MISSING_CONFIG("TargetTrackingScaling", null, null, 50, true),
        CREATE_CUSTOMIZED("TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        UPDATE_CUSTOMIZED("TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        CREATE_MISSING_SPEC("TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        UPDATE_MISSING_SPEC("TargetTrackingScaling", 50.0, null, 50, true),
        CREATE_MISMATCH("TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        UPDATE_MISMATCH("TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        CREATE_MISSING_TARGET("TargetTrackingScaling", null, "ValidationException", 0, false),
        UPDATE_MISSING_TARGET("TargetTrackingScaling", null, "ValidationException", 0, false),
        PARTIAL_TARGET_ONLY_CHANGE("TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_TARGET_AND_METRIC_CHANGE("TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_CLEAR_IN("TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_CLEAR_OUT("TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_ENABLE_IN("TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_TARGET_ONLY_UNCHANGED("TargetTrackingScaling", 50.0, null, 50, false),
        PARTIAL_TARGET_AND_METRIC_UNCHANGED("TargetTrackingScaling", 50.0, null, 50, false),
        PARTIAL_CLEAR_ALL("TargetTrackingScaling", 60.0, null, 60, false);

        final String type;
        final Double value;
        final String error;
        final double expected;
        final boolean unchanged;

        AdmissionCase(String type, Double value, String error, double expected, boolean unchanged) {
            this.type = type;
            this.value = value;
            this.error = error;
            this.expected = expected;
            this.unchanged = unchanged;
        }

        boolean read() {
            return name().startsWith("READ_");
        }

        /** Whether the policy is there already. */
        boolean seeded() {
            return !name().contains("CREATE_");
        }

        boolean partial() {
            return name().startsWith("PARTIAL_");
        }

        /** The optional settings the case sends, which are all the policy has then. */
        void optionalSettings(TargetTrackingScalingPolicyConfiguration.Builder configuration) {
            switch (this) {
                case PARTIAL_CLEAR_IN -> configuration.scaleInCooldown(0);
                case PARTIAL_CLEAR_OUT -> configuration.scaleOutCooldown(0);
                case PARTIAL_ENABLE_IN -> configuration.disableScaleIn(false);
                case PARTIAL_CLEAR_ALL -> configuration.scaleInCooldown(0).scaleOutCooldown(0).disableScaleIn(false);
                default -> { }
            }
        }

        String message() {
            return switch (this) {
                case CREATE_OMITTED_TYPE -> "Scaling policy type must be specified";
                case CREATE_STEP, CREATE_PREDICTIVE, UPDATE_STEP, UPDATE_PREDICTIVE -> "Account is not authorized";
                case CREATE_MISSING_CONFIG -> "TargetTrackingScaling policy configuration must be specified";
                case CREATE_CUSTOMIZED, UPDATE_CUSTOMIZED -> "Scalable dimension dynamodb:table:WriteCapacityUnits "
                        + "does not support CustomizedMetricSpecification.";
                case CREATE_MISSING_SPEC -> "PredefinedMetricSpecification or CustomizedMetricSpecification "
                        + "must be set for target tracking scaling.";
                case CREATE_MISMATCH, UPDATE_MISMATCH -> "Scalable dimension dynamodb:table:WriteCapacityUnits "
                        + "only supports the following predefined metric types: DynamoDBWriteCapacityUtilization";
                case CREATE_MISSING_TARGET, UPDATE_MISSING_TARGET -> "1 validation error detected: Value null at "
                        + "'targetTrackingScalingPolicyConfiguration.targetValue' failed to satisfy constraint: "
                        + "Member must not be null";
                default -> "For predefined metric type DynamoDB" + (read() ? "Read" : "Write") + "CapacityUtilization, "
                        + "target value must be between '10.0' and '90.0', but was '" + value + "'.";
            };
        }
    }
}
