package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CreateStackInstancesRequest;
import software.amazon.awssdk.services.cloudformation.model.CreateStackSetRequest;
import software.amazon.awssdk.services.cloudformation.model.DeleteStackInstancesRequest;
import software.amazon.awssdk.services.cloudformation.model.NameAlreadyExistsException;
import software.amazon.awssdk.services.cloudformation.model.OperationIdAlreadyExistsException;
import software.amazon.awssdk.services.cloudformation.model.StackSetNotFoundException;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationAction;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationStatus;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationSummary;
import software.amazon.awssdk.services.cloudformation.model.UpdateStackSetRequest;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Stack set requests an AWS SDK sends again, with the OperationId or ClientRequestToken it gave them. */
@QuarkusTest
class CloudFormationStackSetRepeatedRequestsIntegrationTest {

    private static final String ACCOUNT = "444444444401";
    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = """
            {"Resources":{"Queue":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}}}}""";

    private final String name = "repeated-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cloudFormation;
    private SqsClient sqs;

    @BeforeEach
    void createClients() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "444444444400", Region.of(REGION));
        sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.of(REGION));
    }

    @AfterEach
    void closeClients() {
        cloudFormation.close();
        sqs.close();
    }

    @Test
    void eachRequestSentAgainIsAnsweredWithWhatItStartedAndDoneOnce() {
        CreateStackSetRequest create = CreateStackSetRequest.builder().stackSetName(name)
                .templateBody(TEMPLATE.formatted(name)).clientRequestToken("token-1").build();
        String id = cloudFormation.createStackSet(create).stackSetId();
        assertEquals(id, cloudFormation.createStackSet(create).stackSetId());
        assertThrows(NameAlreadyExistsException.class, () -> cloudFormation.createStackSet(
                create.toBuilder().clientRequestToken("token-2").build()));

        CreateStackInstancesRequest deploy = CreateStackInstancesRequest.builder().stackSetName(name)
                .accounts(ACCOUNT).regions(REGION).operationId("deploy-1").build();
        assertEquals("deploy-1", cloudFormation.createStackInstances(deploy).operationId());
        assertEquals("deploy-1", cloudFormation.createStackInstances(deploy).operationId());
        assertThrows(OperationIdAlreadyExistsException.class, () -> cloudFormation.createStackInstances(
                deploy.toBuilder().regions("us-west-2").build()));
        assertEquals(1, queues());

        UpdateStackSetRequest update = UpdateStackSetRequest.builder().stackSetName(name).usePreviousTemplate(true)
                .description("updated once").operationId("update-1").build();
        assertEquals("update-1", cloudFormation.updateStackSet(update).operationId());
        assertEquals("update-1", cloudFormation.updateStackSet(update).operationId());

        DeleteStackInstancesRequest remove = DeleteStackInstancesRequest.builder().stackSetName(name)
                .accounts(ACCOUNT).regions(REGION).retainStacks(false).operationId("remove-1").build();
        assertEquals("remove-1", cloudFormation.deleteStackInstances(remove).operationId());
        assertEquals("remove-1", cloudFormation.deleteStackInstances(remove).operationId());
        assertThrows(OperationIdAlreadyExistsException.class, () -> cloudFormation.deleteStackInstances(
                remove.toBuilder().retainStacks(true).build()));
        assertEquals(StackSetOperationStatus.SUCCEEDED, cloudFormation.describeStackSetOperation(request ->
                request.stackSetName(name).operationId("remove-1")).stackSetOperation().status());
        assertEquals(0, queues());
        List<StackSetOperationSummary> operations = cloudFormation.listStackSetOperations(request ->
                request.stackSetName(name)).summaries();
        assertEquals(List.of(StackSetOperationAction.DELETE, StackSetOperationAction.UPDATE,
                StackSetOperationAction.CREATE), operations.stream().map(StackSetOperationSummary::action).toList());

        cloudFormation.deleteStackSet(request -> request.stackSetName(name));
        cloudFormation.deleteStackSet(request -> request.stackSetName(name));
        assertThrows(StackSetNotFoundException.class, () -> cloudFormation.describeStackSet(request ->
                request.stackSetName(name)));
    }

    private int queues() {
        return sqs.listQueues(request -> request.queueNamePrefix(name)).queueUrls().size();
    }
}
