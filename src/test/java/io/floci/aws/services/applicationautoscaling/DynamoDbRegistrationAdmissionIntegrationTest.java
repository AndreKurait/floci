package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.testing.DynamoDbCapacityTargetFixture;
import io.quarkus.test.junit.QuarkusTest;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.applicationautoscaling.model.ApplicationAutoScalingException;
import software.amazon.awssdk.services.applicationautoscaling.model.RegisterScalableTargetRequest;
import software.amazon.awssdk.services.applicationautoscaling.model.RegisterScalableTargetResponse;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableDimension;
import software.amazon.awssdk.services.applicationautoscaling.model.ServiceNamespace;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@Timeout(90)
class DynamoDbRegistrationAdmissionIntegrationTest extends DynamoDbCapacityTargetFixture {
    private static final Logger LOG = Logger.getLogger(DynamoDbRegistrationAdmissionIntegrationTest.class);

    DynamoDbRegistrationAdmissionIntegrationTest() {
        super("ddb-admission-", "DDB_REGISTRATION_ADMISSION", true);
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void registrationRefusesAMissingTableWithoutCreatingATarget(Target target) {
        assertMissingTable();
        exerciseRefusal(target, null, "DynamoDB " + (target.index() ? "index" : "table")
                + " does not exist: " + target.resource(table));
    }

    @ParameterizedTest
    @EnumSource(Target.class)
    void registrationRefusesOnDemandCapacityAndPreservesTheWholeTable(Target target) {
        reserveTable();
        assertEquals(200, dynamo.createTable(CreateTableRequest.builder().tableName(table)
                .billingMode("PAY_PER_REQUEST")
                .attributeDefinitions(attribute("pk"), attribute("selected"), attribute("sibling"))
                .keySchema(key("pk")).globalSecondaryIndexes(
                        GlobalSecondaryIndex.builder().indexName(INDEX).keySchema(key("selected"))
                                .projection(Projection.builder().projectionType("ALL").build()).build(),
                        GlobalSecondaryIndex.builder().indexName(SIBLING).keySchema(key("sibling"))
                                .projection(Projection.builder().projectionType("ALL").build()).build())
                .build()).sdkHttpResponse().statusCode());
        exerciseRefusal(target, activeTable(),
                "Validation failed for scalable target. Reason: PAY_PER_REQUEST table mode is not scalable.");
    }

    private void exerciseRefusal(Target target, ObjectNode before, String message) {
        Map<String, ObjectNode> targetsBefore = targets();
        Map<String, ObjectNode> policiesBefore = policies();
        reservedTargets.add(target);
        LOG.infov("DDB_REGISTRATION_ADMISSION_TARGET_RESERVED marker={0} resource={1} dimension={2}",
                marker, target.resource(table), target.dimension());
        RegistrationAttempt attempt = register(target);
        Map<String, ObjectNode> targetsAfter = targets();
        Map<String, ObjectNode> policiesAfter = policies();
        ObjectNode after = before == null ? null : activeTable();
        if (before == null) {
            assertMissingTable();
        }
        LOG.infov("DDB_REGISTRATION_ADMISSION_CASE marker={0} dimension={1} status={2} code={3}"
                        + " before={4} after={5} targetsBefore={6} targetsAfter={7}"
                        + " policiesBefore={8} policiesAfter={9}",
                marker, target.dimension(), attempt.status(), attempt.code(), before, after,
                targetsBefore, targetsAfter, policiesBefore, policiesAfter);
        assertAll("Admission refuses the request without changing either complete resource collection",
                () -> assertEquals(400, attempt.status()),
                () -> assertEquals("ValidationException", attempt.code()),
                () -> assertEquals(message, attempt.message()),
                () -> assertEquals(before, after),
                () -> assertEquals(Map.of(), targetsBefore),
                () -> assertEquals(targetsBefore, targetsAfter),
                () -> assertEquals(Map.of(), policiesBefore),
                () -> assertEquals(policiesBefore, policiesAfter));
    }

    private RegistrationAttempt register(Target target) {
        try {
            RegisterScalableTargetResponse response = scaling.registerScalableTarget(
                    RegisterScalableTargetRequest.builder().serviceNamespace(ServiceNamespace.DYNAMODB)
                            .resourceId(target.resource(table))
                            .scalableDimension(ScalableDimension.fromValue(target.dimension()))
                            .minCapacity(1).maxCapacity(5).build());
            return new RegistrationAttempt(response.sdkHttpResponse().statusCode(), null, null);
        } catch (ApplicationAutoScalingException failure) {
            return new RegistrationAttempt(failure.statusCode(), failure.awsErrorDetails().errorCode(),
                    failure.awsErrorDetails().errorMessage());
        }
    }

    private void assertMissingTable() {
        ResourceNotFoundException failure = assertThrows(ResourceNotFoundException.class,
                () -> dynamo.describeTable(request -> request.tableName(table)));
        assertEquals(400, failure.statusCode());
    }

    private record RegistrationAttempt(int status, String code, String message) {}
}
