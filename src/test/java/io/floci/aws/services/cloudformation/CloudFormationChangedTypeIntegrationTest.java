package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.NestedTemplates;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackInstance;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.CfnStackTestSupport.physicalId;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CloudFormation refuses an update that gives a logical ID another type. A table that is not the stack's has the name
 * of the stack's bucket and an item.
 */
@QuarkusTest
class CloudFormationChangedTypeIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String REFUSED = "Update of resource type is not permitted. The new template modifies "
            + "resource type of the following resources: [Store]";
    private static final String BUCKET = """
            {"Resources": {"Store": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%s"}}}}""";
    private static final String TABLE = """
            {"Resources": {"Store": {"Type": "AWS::DynamoDB::Table", "Properties": {"TableName": "%s-table",
              "BillingMode": "PAY_PER_REQUEST", "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
              "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}]}}}}""";
    private static final String PARENT = """
            {"Resources": {"Child": {"Type": "AWS::CloudFormation::Stack", "Properties": {"TemplateURL": "%s"}}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("changed-type");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void makeTheTable() {
        tables().createTable(request -> request.tableName(stack.name()).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(each -> each.attributeName("id").attributeType(ScalarAttributeType.S))
                .keySchema(each -> each.attributeName("id").keyType(KeyType.HASH)));
        tables().putItem(request -> request.tableName(stack.name()).item(Map.of("id", AttributeValue.fromS("kept"))));
    }

    @AfterEach
    void deleteTheTable() {
        tables().deleteTable(request -> request.tableName(stack.name()));
    }

    @Test
    void theStackAndTheOtherTableStayAsTheyWere() {
        stack.create(BUCKET.formatted(stack.name()));

        assertAwsError("ValidationError", 400, REFUSED, () -> cloudFormation().updateStack(request ->
                request.stackName(stack.name()).templateBody(TABLE.formatted(stack.name()))));

        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "CREATE_COMPLETE");
        assertOnlyTheBucketIsTheStacks(stack.name());
    }

    @Test
    void aNestedStackIsNotChanged() {
        String former = NestedTemplates.host(stack.name() + "-former", BUCKET.formatted(stack.name()));
        String changed = NestedTemplates.host(stack.name() + "-changed", TABLE.formatted(stack.name()));
        try {
            stack.create(PARENT.formatted(former));
            String child = physicalId(cloudFormation(), stack.name(), "Child");

            stack.update(PARENT.formatted(changed), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(REFUSED, CfnStackWaits.failedResourceReason(stack.name()));
            assertEquals(child, physicalId(cloudFormation(), stack.name(), "Child"));
            CfnStackWaits.awaitStatus(cloudFormation(), child, "CREATE_COMPLETE");
            assertOnlyTheBucketIsTheStacks(child);
        } finally {
            NestedTemplates.delete(stack.name() + "-former");
            NestedTemplates.delete(stack.name() + "-changed");
        }
    }

    @Test
    void anInstanceOfAStackSetTellsTheReason() {
        cloudFormation().createStackSet(request -> request.stackSetName(stack.name())
                .templateBody(BUCKET.formatted(stack.name())));
        cloudFormation().createStackInstances(request -> request.stackSetName(stack.name()).accounts(ACCOUNT)
                .regions(REGION));

        cloudFormation().updateStackSet(request -> request.stackSetName(stack.name())
                .templateBody(TABLE.formatted(stack.name())));

        StackInstance instance = cloudFormation().describeStackInstance(request -> request.stackSetName(stack.name())
                .stackInstanceAccount(ACCOUNT).stackInstanceRegion(REGION)).stackInstance();
        assertEquals("FAILED", instance.stackInstanceStatus().detailedStatusAsString());
        assertTrue(instance.statusReason().contains(REFUSED), instance.statusReason());
        assertTrue(hasTheBucket());

        cloudFormation().deleteStackInstances(request -> request.stackSetName(stack.name()).accounts(ACCOUNT)
                .regions(REGION).retainStacks(false));
        cloudFormation().deleteStackSet(request -> request.stackSetName(stack.name()));
        assertTheTableHasItsItem();
    }

    private void assertOnlyTheBucketIsTheStacks(String stackName) {
        assertEquals(stack.name(), physicalId(cloudFormation(), stackName, "Store"));
        CfnStackWaits.deleteStack(cloudFormation(), stack.name());
        assertFalse(hasTheBucket());
        assertTheTableHasItsItem();
    }

    private void assertTheTableHasItsItem() {
        assertEquals(List.of(Map.of("id", AttributeValue.fromS("kept"))),
                tables().scan(request -> request.tableName(stack.name())).items());
    }

    private boolean hasTheBucket() {
        return stack.client(S3Client.builder().forcePathStyle(true)).listBuckets().buckets().stream()
                .anyMatch(each -> stack.name().equals(each.name()));
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }

    private DynamoDbClient tables() {
        return stack.client(DynamoDbClient.builder());
    }
}
