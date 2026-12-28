package io.floci.aws.services.stepfunctions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RefusedTaskErrorTest {

    /** The names AWS's evaluation suite records for a refused task. */
    @ParameterizedTest
    @CsvSource({"DynamoDB., DynamoDB.AmazonDynamoDBException", "ECS., ECS.AccessDeniedException",
            "EventBridge., EventBridge.AmazonEventBridgeException", "SQS., SQS.AmazonSQSException",
            "SNS., SNS.AuthorizationErrorException", "StepFunctions., StepFunctions.AWSStepFunctionsException",
            "SecretsManager., SecretsManager.SecretsManagerException", "Sfn., Sfn.SfnException"})
    void aRefusalIsNamedAsAwsRecordsIt(String errorPrefix, String error) {
        assertEquals(error, RefusedTaskError.of(errorPrefix));
    }

    /** The base exception of the service's client, for an operation that declares no exception for a refusal. */
    @ParameterizedTest
    @CsvSource({"CloudFormation., CloudFormation.CloudFormationException", "DynamoDb., DynamoDb.DynamoDbException",
            "EMR., EMR.AmazonElasticMapReduceException", "EmrServerless., EmrServerless.EmrServerlessException",
            "Lambda., Lambda.LambdaException", "RedshiftData., RedshiftData.RedshiftDataException",
            "S3., S3.S3Exception", "Scheduler., Scheduler.SchedulerException", "Sqs., Sqs.SqsException"})
    void aRefusalTheOperationDoesNotDeclareIsTheClientsBaseException(String errorPrefix, String error) {
        assertEquals(error, RefusedTaskError.of(errorPrefix));
    }

    @ParameterizedTest
    @CsvSource({"Ecs., Ecs.AccessDeniedException", "RdsData., RdsData.AccessDeniedException",
            "Sns., Sns.AuthorizationErrorException"})
    void aRefusalTheOperationDeclaresKeepsItsName(String errorPrefix, String error) {
        assertEquals(error, RefusedTaskError.of(errorPrefix));
    }

    @Test
    void onlyARefusalOfTheServiceIsRenamed() {
        assertEquals("S3.S3Exception", RefusedTaskError.named("S3.", "AccessDenied"));
        assertEquals("DynamoDB.AmazonDynamoDBException", RefusedTaskError.named("DynamoDB.", "AccessDeniedException"));
        assertEquals("S3.NoSuchKey", RefusedTaskError.named("S3.", "NoSuchKey"));
        assertEquals("Scheduler.SchedulerException",
                AslExecutor.sdkExceptionName("Scheduler", "AccessDeniedException"));
        assertEquals("Sfn.StateMachineDoesNotExistException",
                AslExecutor.sdkExceptionName("Sfn", "StateMachineDoesNotExist"));
    }
}
