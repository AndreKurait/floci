package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.testing.DynamoDbCapacityTargetFixture;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@Timeout(90)
class DynamoDbRegistrationAdmissionIntegrationTest extends DynamoDbCapacityTargetFixture {

    @ParameterizedTest
    @EnumSource(Target.class)
    void registrationRefusesAMissingTableWithoutCreatingATarget(Target target) {
        assertRefused(target, "DynamoDB " + (target.index() ? "index" : "table") + " does not exist: "
                + target.resource(TABLE));
        assertAwsError("ResourceNotFoundException", 400,
                () -> dynamo.describeTable(request -> request.tableName(TABLE)));
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void registrationRefusesOnDemandCapacityAndPreservesTheWholeTable(Target target) {
        createOnDemand();
        ObjectNode before = activeTable();
        assertRefused(target,
                "Validation failed for scalable target. Reason: PAY_PER_REQUEST table mode is not scalable.");
        assertEquals(before, activeTable());
    }

    private void assertRefused(Target target, String message) {
        assertAwsError("ValidationException", 400, message, () -> scaling.registerScalableTarget(request -> request
                .serviceNamespace("dynamodb").resourceId(target.resource(TABLE))
                .scalableDimension(target.dimension()).minCapacity(1).maxCapacity(5)));
        assertEquals(List.of(), targets());
        assertEquals(List.of(), scaling.describeScalingPolicies(request -> request.serviceNamespace("dynamodb"))
                .scalingPolicies());
    }
}
