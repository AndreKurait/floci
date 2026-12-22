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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.util.List;

/**
 * Bounded SDK admission observations use fixed capacity and do not produce a scaling workload, for
 * the write dimension and, in the {@code READ_} cases, the read dimension.
 */
@QuarkusTest
@TestProfile(PolicyWorkloadClockProfile.class)
@Timeout(120)
class DynamoDbPolicyAdmissionContractIntegrationTest {
    final DynamoDbOwnedScope scope =
            new DynamoDbOwnedScope("policy-admission-", "dynamodb-policy-admission-contract-wire", true);
    @Inject
    PolicyWorkloadTimeline timeline;
    @Inject
    BeanManager beans;

    @BeforeEach
    void reserveOwnedFixedCapacityTable() {
        scope.open(timeline, true);
        scope.createTable(1L, beans);
    }

    @ParameterizedTest
    @EnumSource(AdmissionCase.class)
    void policyAdmissionPreservesRefusedStateAndDistinguishesNoOpFromChangedConfiguration(AdmissionCase test) {
        scope.registerTarget("table/" + scope.table,
                "dynamodb:table:" + (test.read() ? "Read" : "Write") + "CapacityUnits", 1);
        scope.assertAdmission(test.name(), test.update ? scope.request("TargetTrackingScaling", 50.0) : null,
                scope.request(test.type, test.value), test.error, test.error == null ? null : test.message(),
                test.expected, test.unchanged, (before, after) -> List.of());
    }

    enum AdmissionCase {
        CREATE_OMITTED_TYPE(false, null, 50.0, "ValidationException", 0, false),
        CREATE_STEP(false, "StepScaling", null, "AccessDeniedException", 0, false),
        CREATE_PREDICTIVE(false, "PredictiveScaling", null, "AccessDeniedException", 0, false),
        UPDATE_STEP(true, "StepScaling", null, "AccessDeniedException", 0, false),
        UPDATE_PREDICTIVE(true, "PredictiveScaling", null, "AccessDeniedException", 0, false),
        UPDATE_OMITTED_TYPE(true, null, 60.0, null, 60, false),
        UPDATE_19_99(true, "TargetTrackingScaling", 19.99, null, 19.99, false),
        UPDATE_20(true, "TargetTrackingScaling", 20.0, null, 20, false),
        UPDATE_90(true, "TargetTrackingScaling", 90.0, null, 90, false),
        UPDATE_90_01(true, "TargetTrackingScaling", 90.01, "ValidationException", 0, false),
        CREATE_19_99(false, "TargetTrackingScaling", 19.99, null, 19.99, false),
        CREATE_90_01(false, "TargetTrackingScaling", 90.01, "ValidationException", 0, false),
        UPDATE_NO_OP(true, "TargetTrackingScaling", 50.0, null, 50, true),
        UPDATE_EXPLICIT_TYPE_OMITTED_CONFIG(true, "TargetTrackingScaling", null, null, 50, true),
        UPDATE_OMITTED_TYPE_AND_CONFIG(true, null, null, null, 50, true),
        UPDATE_9_99(true, "TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        UPDATE_10(true, "TargetTrackingScaling", 10.0, null, 10, false),
        UPDATE_25(true, "TargetTrackingScaling", 25.0, null, 25, false),
        UPDATE_25_01(true, "TargetTrackingScaling", 25.01, null, 25.01, false),
        CREATE_9_99(false, "TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        CREATE_10(false, "TargetTrackingScaling", 10.0, null, 10, false),
        READ_CREATE_9_99(false, "TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        READ_CREATE_10(false, "TargetTrackingScaling", 10.0, null, 10, false),
        READ_CREATE_90(false, "TargetTrackingScaling", 90.0, null, 90, false),
        READ_CREATE_90_01(false, "TargetTrackingScaling", 90.01, "ValidationException", 0, false),
        READ_UPDATE_9_99(true, "TargetTrackingScaling", 9.99, "ValidationException", 0, false),
        READ_UPDATE_10(true, "TargetTrackingScaling", 10.0, null, 10, false),
        READ_UPDATE_90(true, "TargetTrackingScaling", 90.0, null, 90, false),
        READ_UPDATE_90_01(true, "TargetTrackingScaling", 90.01, "ValidationException", 0, false);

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

        boolean read() {
            return name().startsWith("READ_");
        }

        String message() {
            if ("AccessDeniedException".equals(error)) {
                return "Account is not authorized";
            }
            if (this == CREATE_OMITTED_TYPE) {
                return "Scaling policy type must be specified";
            }
            return "For predefined metric type DynamoDB" + (read() ? "Read" : "Write") + "CapacityUtilization, "
                    + "target value must be between '10.0' and '90.0', but was '" + value + "'.";
        }
    }

    @AfterEach
    void independentlyRemoveOwnedAdmissionResourcesThenSaveCapture() throws IOException {
        scope.independentlyRemoveOwnedResourcesThenSaveCapture();
    }
}
