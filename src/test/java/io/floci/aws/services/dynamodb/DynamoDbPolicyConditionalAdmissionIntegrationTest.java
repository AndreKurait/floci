package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PolicyWorkloadClockProfile;
import io.floci.aws.testing.PolicyWorkloadTimeline;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.applicationautoscaling.model.PutScalingPolicyRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.TargetTrackingScalingPolicyConfiguration;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Bounded SDK admission observations use fixed capacity and do not produce a scaling workload. */
@QuarkusTest
@TestProfile(PolicyWorkloadClockProfile.class)
@Timeout(120)
class DynamoDbPolicyConditionalAdmissionIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("policy-admission-", "dynamodb-policy-conditional-admission-wire", true);
    @Inject
    PolicyWorkloadTimeline timeline;
    @Inject
    BeanManager beans;

    @BeforeEach
    void reserveOwnedFixedCapacityTableAndTarget() {
        scope.open(timeline, true);
        scope.createTable(1L, beans);
        scope.registerTarget("table/" + scope.table, "dynamodb:table:WriteCapacityUnits", 1);
    }

    @ParameterizedTest
    @EnumSource(AdmissionCase.class)
    void policyAdmissionPreservesRefusedStateAndDistinguishesNoOpFromChangedConfiguration(AdmissionCase test) {
        PutScalingPolicyRequest seed = null;
        if (test.update) {
            seed = scope.request("TargetTrackingScaling", 50.0);
            if (test.partial()) {
                seed = seed.toBuilder().targetTrackingScalingPolicyConfiguration(seed
                        .targetTrackingScalingPolicyConfiguration().toBuilder()
                        .scaleInCooldown(7).scaleOutCooldown(11).disableScaleIn(true).build()).build();
            }
        }
        scope.assertAdmission(test.name(), seed, request(test), test.error,
                test.error == null ? null : test.message(), test.expected, test.unchanged, (before, after) -> {
                    List<Executable> assertions = new ArrayList<>();
                    assertions.add(() -> assertEquals(test.expectedConfiguration(), after.policies().getFirst()
                            .targetTrackingScalingPolicyConfiguration(), "Complete resolved configuration"));
                    if (test.partial()) {
                        assertions.add(() -> assertEquals(3, before.alarms().size(), "Disabled scale-in omits consumed low"));
                        assertions.add(() -> assertEquals(TargetTrackingScalingPolicyConfiguration.builder().targetValue(50.0)
                                .predefinedMetricSpecification(metric -> metric.predefinedMetricType("DynamoDBWriteCapacityUtilization"))
                                .scaleInCooldown(7).scaleOutCooldown(11).disableScaleIn(true).build(), before.policies()
                                .getFirst().targetTrackingScalingPolicyConfiguration(), "Explicit prior optional settings"));
                        assertions.add(() -> assertTrue(before.alarms().stream().noneMatch(alarm ->
                                "ConsumedWriteCapacityUnits".equals(alarm.metricName())
                                        && "LessThanThreshold".equals(alarm.comparisonOperatorAsString()))));
                    }
                    return assertions;
                });
    }

    private PutScalingPolicyRequest request(AdmissionCase test) {
        PutScalingPolicyRequest.Builder builder = scope.request(test.type, test.value).toBuilder();
        TargetTrackingScalingPolicyConfiguration.Builder configuration =
                TargetTrackingScalingPolicyConfiguration.builder();
        if (test.value != null) {
            configuration.targetValue(test.value);
        }
        switch (test) {
            case CREATE_MISSING_CONFIG, UPDATE_MISSING_CONFIG -> {
                return builder.targetTrackingScalingPolicyConfiguration((TargetTrackingScalingPolicyConfiguration) null).build();
            }
            case CREATE_CUSTOMIZED, UPDATE_CUSTOMIZED -> configuration.customizedMetricSpecification(metric -> metric
                    .namespace("Floci/Parity").metricName("Capacity").statistic("Sum").unit("Count"));
            case CREATE_MISMATCH, UPDATE_MISMATCH -> configuration.predefinedMetricSpecification(metric -> metric
                    .predefinedMetricType("DynamoDBReadCapacityUtilization"));
            case CREATE_MISSING_TARGET, UPDATE_MISSING_TARGET,
                    PARTIAL_TARGET_AND_METRIC_CHANGE, PARTIAL_TARGET_AND_METRIC_UNCHANGED ->
                    configuration.predefinedMetricSpecification(metric -> metric.predefinedMetricType("DynamoDBWriteCapacityUtilization"));
            case PARTIAL_CLEAR_IN -> configuration.scaleInCooldown(0);
            case PARTIAL_CLEAR_OUT -> configuration.scaleOutCooldown(0);
            case PARTIAL_ENABLE_IN -> configuration.disableScaleIn(false);
            case PARTIAL_CLEAR_ALL -> configuration.scaleInCooldown(0).scaleOutCooldown(0).disableScaleIn(false);
            default -> { }
        }
        return builder.targetTrackingScalingPolicyConfiguration(configuration.build()).build();
    }

    enum AdmissionCase {
        CREATE_MISSING_CONFIG(false, "TargetTrackingScaling", null, "ValidationException", 0, false),
        UPDATE_MISSING_CONFIG(true, "TargetTrackingScaling", null, null, 50, true),
        CREATE_CUSTOMIZED(false, "TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        UPDATE_CUSTOMIZED(true, "TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        CREATE_MISSING_SPEC(false, "TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        UPDATE_MISSING_SPEC(true, "TargetTrackingScaling", 50.0, null, 50, true),
        CREATE_MISMATCH(false, "TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        UPDATE_MISMATCH(true, "TargetTrackingScaling", 50.0, "ValidationException", 0, false),
        CREATE_MISSING_TARGET(false, "TargetTrackingScaling", null, "ValidationException", 0, false),
        UPDATE_MISSING_TARGET(true, "TargetTrackingScaling", null, "ValidationException", 0, false),
        PARTIAL_TARGET_ONLY_CHANGE(true, "TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_TARGET_AND_METRIC_CHANGE(true, "TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_CLEAR_IN(true, "TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_CLEAR_OUT(true, "TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_ENABLE_IN(true, "TargetTrackingScaling", 60.0, null, 60, false),
        PARTIAL_TARGET_ONLY_UNCHANGED(true, "TargetTrackingScaling", 50.0, null, 50, false),
        PARTIAL_TARGET_AND_METRIC_UNCHANGED(true, "TargetTrackingScaling", 50.0, null, 50, false),
        PARTIAL_CLEAR_ALL(true, "TargetTrackingScaling", 60.0, null, 60, false);

        final boolean update;
        final String type;
        final Double value;
        final String error;
        final double expected;
        final boolean unchanged;

        AdmissionCase(boolean update, String type, Double value, String error, double expected, boolean unchanged) {
            this.update = update;
            this.type = type;
            this.value = value;
            this.error = error;
            this.expected = expected;
            this.unchanged = unchanged;
        }

        boolean partial() {
            return name().startsWith("PARTIAL_");
        }

        TargetTrackingScalingPolicyConfiguration expectedConfiguration() {
            TargetTrackingScalingPolicyConfiguration.Builder configuration =
                    TargetTrackingScalingPolicyConfiguration.builder().targetValue(expected)
                            .predefinedMetricSpecification(metric -> metric.predefinedMetricType("DynamoDBWriteCapacityUtilization"));
            switch (this) {
                case PARTIAL_CLEAR_IN -> configuration.scaleInCooldown(0);
                case PARTIAL_CLEAR_OUT -> configuration.scaleOutCooldown(0);
                case PARTIAL_ENABLE_IN -> configuration.disableScaleIn(false);
                case PARTIAL_CLEAR_ALL -> configuration.scaleInCooldown(0).scaleOutCooldown(0).disableScaleIn(false);
                default -> { }
            }
            return configuration.build();
        }

        String message() {
            return switch (this) {
                case CREATE_MISSING_CONFIG -> "TargetTrackingScaling policy configuration must be specified";
                case CREATE_CUSTOMIZED, UPDATE_CUSTOMIZED ->
                        "Scalable dimension dynamodb:table:WriteCapacityUnits does not support CustomizedMetricSpecification.";
                case CREATE_MISSING_SPEC ->
                        "PredefinedMetricSpecification or CustomizedMetricSpecification must be set for target tracking scaling.";
                case CREATE_MISMATCH, UPDATE_MISMATCH -> "Scalable dimension dynamodb:table:WriteCapacityUnits "
                        + "only supports the following predefined metric types: DynamoDBWriteCapacityUtilization";
                case CREATE_MISSING_TARGET, UPDATE_MISSING_TARGET -> "1 validation error detected: Value null at "
                        + "'targetTrackingScalingPolicyConfiguration.targetValue' failed to satisfy constraint: Member must not be null";
                default -> throw new IllegalStateException("No expected refusal for " + this);
            };
        }
    }

    @AfterEach
    void independentlyRemoveOwnedAdmissionResourcesThenSaveCapture() throws IOException {
        scope.independentlyRemoveOwnedResourcesThenSaveCapture();
    }
}
