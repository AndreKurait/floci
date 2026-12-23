package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.PointInTimeRecoveryStatus;
import software.amazon.awssdk.services.dynamodb.model.SSEStatus;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;

import java.util.UUID;

import static io.floci.aws.testing.AwsTestClients.create;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SamSimpleTableIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private final String stackName = "sam-simple-table-" + UUID.randomUUID();

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void theTableIsCreatedAndUpdatedWithItsSettings() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             DynamoDbClient dynamoDb = create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(template("""
                          ProvisionedThroughput: {ReadCapacityUnits: 3, WriteCapacityUnits: 2}
                          SSESpecification: {SSEEnabled: true}
                          PointInTimeRecoverySpecification: {PointInTimeRecoveryEnabled: true}
                    """)).capabilities(Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
            TableDescription table = dynamoDb.describeTable(request -> request.tableName(stackName)).table();
            assertEquals(3, table.provisionedThroughput().readCapacityUnits());
            assertEquals(SSEStatus.ENABLED, table.sseDescription().status());
            assertEquals(PointInTimeRecoveryStatus.ENABLED, recovery(dynamoDb));

            cfn.updateStack(request -> request.stackName(stackName).templateBody(template("""
                          PointInTimeRecoverySpecification: {PointInTimeRecoveryEnabled: false}
                    """)).capabilities(Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals(BillingMode.PAY_PER_REQUEST, dynamoDb.describeTable(request -> request.tableName(stackName))
                    .table().billingModeSummary().billingMode());
            assertEquals(PointInTimeRecoveryStatus.DISABLED, recovery(dynamoDb));
        }
    }

    private PointInTimeRecoveryStatus recovery(DynamoDbClient dynamoDb) {
        return dynamoDb.describeContinuousBackups(request -> request.tableName(stackName))
                .continuousBackupsDescription().pointInTimeRecoveryDescription().pointInTimeRecoveryStatus();
    }

    private String template(String settings) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Table:
                    Type: AWS::Serverless::SimpleTable
                    Properties:
                      TableName: %s
                """.formatted(stackName) + settings;
    }
}
