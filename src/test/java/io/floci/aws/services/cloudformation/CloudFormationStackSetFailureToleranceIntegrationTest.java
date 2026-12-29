package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.OperationResultFilterName;
import software.amazon.awssdk.services.cloudformation.model.RegionConcurrencyType;
import software.amazon.awssdk.services.cloudformation.model.StackInstance;
import software.amazon.awssdk.services.cloudformation.model.StackInstanceDetailedStatus;
import software.amazon.awssdk.services.cloudformation.model.StackInstanceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperation;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationResultStatus;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationResultSummary;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationStatus;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A stack set deployed to two Regions, of which the first has a parameter of the template's name already, as AWS's
 * public evaluation suite deploys it.
 */
@QuarkusTest
class CloudFormationStackSetFailureToleranceIntegrationTest {

    private static final String ACCOUNT = "444444444403";
    private static final String FIRST = "us-east-1";
    private static final String SECOND = "us-west-2";
    private static final String TEMPLATE = """
            {"Resources":{"Param":{"Type":"AWS::SSM::Parameter",
              "Properties":{"Name":"%s","Type":"String","Value":"written-by-stack-set"}}}}""";

    private final String name = "tolerance-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cloudFormation;
    private SsmClient first;
    private SsmClient second;

    @BeforeEach
    void plantTheParameterInTheFirstRegion() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "444444444402", Region.of(FIRST));
        first = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.of(FIRST));
        second = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.of(SECOND));
        first.putParameter(request -> request.name(name).value("planted").type(ParameterType.STRING));
        cloudFormation.createStackSet(request -> request.stackSetName(name).templateBody(TEMPLATE.formatted(name)));
    }

    @AfterEach
    void closeClients() {
        cloudFormation.close();
        first.close();
        second.close();
    }

    @Test
    void withoutToleranceTheSecondRegionIsCancelledAndDeployedByTheNextRequest() {
        StackSetOperation failed = deploy(0);

        assertEquals(StackSetOperationStatus.FAILED, failed.status());
        assertEquals(1, failed.statusDetails().failedStackInstancesCount());
        assertEquals(Map.of(FIRST, StackSetOperationResultStatus.FAILED, SECOND,
                StackSetOperationResultStatus.CANCELLED), results(failed));
        assertEquals(StackInstanceDetailedStatus.FAILED, instance(FIRST).stackInstanceStatus().detailedStatus());
        assertNotNull(instance(FIRST).stackId());
        assertEquals(StackInstanceDetailedStatus.CANCELLED, instance(SECOND).stackInstanceStatus().detailedStatus());
        assertEquals(StackInstanceStatus.OUTDATED, instance(SECOND).status());
        assertNull(instance(SECOND).stackId());
        assertThrows(ParameterNotFoundException.class, () -> value(second));
        assertEquals("planted", value(first));

        first.deleteParameter(request -> request.name(name));
        StackSetOperation again = deploy(0);

        assertEquals(StackSetOperationStatus.SUCCEEDED, again.status());
        assertEquals(StackInstanceStatus.CURRENT, instance(FIRST).status());
        assertEquals(again.operationId(), instance(SECOND).lastOperationId());
        assertEquals("written-by-stack-set", value(first));
        assertEquals("written-by-stack-set", value(second));
        deleteAll();
        assertThrows(ParameterNotFoundException.class, () -> value(first));
        assertThrows(ParameterNotFoundException.class, () -> value(second));
    }

    @Test
    void aToleratedFailureLetsTheSecondRegionBeDeployed() {
        StackSetOperation operation = deploy(1);

        assertEquals(StackSetOperationStatus.SUCCEEDED, operation.status());
        assertEquals(1, operation.statusDetails().failedStackInstancesCount());
        assertEquals(Map.of(FIRST, StackSetOperationResultStatus.FAILED, SECOND,
                StackSetOperationResultStatus.SUCCEEDED), results(operation));
        assertEquals(StackInstanceStatus.OUTDATED, instance(FIRST).status());
        assertEquals(StackInstanceStatus.CURRENT, instance(SECOND).status());
        assertEquals("planted", value(first));
        assertEquals("written-by-stack-set", value(second));
        assertEquals(1, cloudFormation.listStackSetOperationResults(request -> request.stackSetName(name)
                .operationId(operation.operationId()).filters(filter -> filter
                        .name(OperationResultFilterName.OPERATION_RESULT_STATUS).values("FAILED"))).summaries().size());
        deleteAll();
        assertEquals("planted", value(first));
    }

    private StackSetOperation deploy(int tolerance) {
        String id = cloudFormation.createStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT)
                .regions(FIRST, SECOND).operationPreferences(preferences -> preferences
                        .regionConcurrencyType(RegionConcurrencyType.SEQUENTIAL).regionOrder(FIRST, SECOND)
                        .maxConcurrentCount(1).failureToleranceCount(tolerance))).operationId();
        return operation(id);
    }

    private void deleteAll() {
        String id = cloudFormation.deleteStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT)
                .regions(FIRST, SECOND).retainStacks(false)).operationId();
        assertEquals(StackSetOperationStatus.SUCCEEDED, operation(id).status());
        cloudFormation.deleteStackSet(request -> request.stackSetName(name));
    }

    private StackSetOperation operation(String id) {
        return cloudFormation.describeStackSetOperation(request -> request.stackSetName(name).operationId(id))
                .stackSetOperation();
    }

    private Map<String, StackSetOperationResultStatus> results(StackSetOperation operation) {
        return cloudFormation.listStackSetOperationResultsPaginator(request -> request.stackSetName(name)
                        .operationId(operation.operationId()).maxResults(1)).summaries().stream()
                .collect(Collectors.toMap(StackSetOperationResultSummary::region,
                        StackSetOperationResultSummary::status));
    }

    private StackInstance instance(String region) {
        return cloudFormation.describeStackInstance(request -> request.stackSetName(name)
                .stackInstanceAccount(ACCOUNT).stackInstanceRegion(region)).stackInstance();
    }

    private String value(SsmClient region) {
        return region.getParameter(request -> request.name(name)).parameter().value();
    }
}
