package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsTestClients.create;
import static io.floci.aws.testing.CfnRequests.describe;
import static io.floci.aws.testing.CfnRequests.output;
import static io.floci.aws.testing.CfnRequests.physicalIdUnauthenticated;
import static io.floci.aws.testing.CfnRequests.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A SAM application is deployed as a nested stack, whose template uses SAM itself, and leaves with its parent. */
@QuarkusTest
class SamApplicationIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private final String stackName = "sam-application-" + UUID.randomUUID();
    private final String bucket = stackName + "-t";

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
        try (S3Client s3 = create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1)) {
            s3.deleteObject(request -> request.bucket(bucket).key("orders.yaml"));
            s3.deleteBucket(request -> request.bucket(bucket));
        }
    }

    @Test
    void theApplicationsTemplateIsDeployedWithItsParameters() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             DynamoDbClient dynamo = create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
             S3Client s3 = create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1)) {
            s3.createBucket(request -> request.bucket(bucket));
            s3.putObject(request -> request.bucket(bucket).key("orders.yaml"), RequestBody.fromString("""
                    Transform: AWS::Serverless-2016-10-31
                    Parameters: {KeyName: {Type: String}}
                    Resources:
                      Orders:
                        Type: AWS::Serverless::SimpleTable
                        Properties: {PrimaryKey: {Name: !Ref KeyName, Type: String}}
                    Outputs: {Table: {Value: !Ref Orders}}
                    """));

            cfn.createStack(request -> request.stackName(stackName).templateBody(template("orderId"))
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
            String table = output(describe(stackName, null), "Table");
            assertEquals("orderId", keyOf(dynamo, table));
            String nested = physicalIdUnauthenticated(stackName, "App");
            assertTrue(nested.contains(":stack/" + stackName + "-App"), nested);
            assertEquals(Map.of("lambda:createdBy", "SAM", "team", "data"), tags(nested));

            cfn.updateStack(request -> request.stackName(stackName).templateBody(template("customerId"))
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals(nested, physicalIdUnauthenticated(stackName, "App"));
            assertEquals("customerId", keyOf(dynamo, output(describe(stackName, null), "Table")));
        }
    }

    private static String keyOf(DynamoDbClient dynamo, String table) {
        return dynamo.describeTable(request -> request.tableName(table)).table().keySchema().getFirst()
                .attributeName();
    }

    private String template(String key) {
        return """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  App:
                    Type: AWS::Serverless::Application
                    Properties:
                      Location: http://localhost/%s/orders.yaml
                      Parameters: {KeyName: %s}
                      Tags: {team: data}
                Outputs: {Table: {Value: !GetAtt App.Outputs.Table}}
                """.formatted(bucket, key);
    }
}
