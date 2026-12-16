package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DeletionProtectionEnabled} on {@code AWS::DynamoDB::Table}, as AWS answers it: a protected table fails the
 * stack's delete and its create rollback whether the stack or the DynamoDB API turned the protection on, dropping
 * the property turns protection off, a stack that never declared it leaves it alone, and a failed update puts it back.
 */
@QuarkusTest
class CloudFormationDynamoDbProtectionIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {"Orders": {"Type": "AWS::DynamoDB::Table", "Properties": {
               "TableName": "%s", "BillingMode": "PAY_PER_REQUEST",
               "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
               "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
               "Tags": [{"Key": "revision", "Value": "%s"}]%s}}%s}}
            """;

    private CloudFormationClient cloudFormation;
    private DynamoDbClient dynamoDb;
    private String stack;
    private String table;
    private boolean deleted;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void clients() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        stack = "cfn-protection-" + UUID.randomUUID();
        table = "orders-" + UUID.randomUUID();
        // Run in reverse: protection off so the stack can go, then the stack, then the clients.
        cleanup.register(cloudFormation::close);
        cleanup.register(dynamoDb::close);
        cleanup.register(() -> {
            if (!deleted) {
                CfnStackWaits.deleteStack(cloudFormation, stack);
            }
        });
        cleanup.register(() -> {
            try {
                protection(false);
            } catch (ResourceNotFoundException expected) {
                // The stack's delete already removed the table.
            }
        });
    }

    @Test
    void aDeclaredProtectionFailsTheStackDeleteUntilItIsTurnedOff() {
        create(", \"DeletionProtectionEnabled\": true");
        assertTrue(protectedNow());

        cloudFormation.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(cloudFormation, stack, "DELETE_FAILED");
        assertTrue(protectedNow(), "the table survives the failed delete");

        protection(false);
        CfnStackWaits.deleteStack(cloudFormation, stack);
        deleted = true;
    }

    @Test
    void protectionTurnedOnOutsideTheStackAlsoFailsItsDelete() {
        create("");
        protection(true);

        cloudFormation.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(cloudFormation, stack, "DELETE_FAILED");
        assertTrue(protectedNow());
    }

    @Test
    void anUpdateThatDropsTheDeclaredProtectionTurnsItOff() {
        create(", \"DeletionProtectionEnabled\": true");

        CfnStackWaits.updateStack(cloudFormation, stack, template("after", "", ""), "UPDATE_COMPLETE");

        assertFalse(protectedNow());
    }

    @Test
    void anUpdateLeavesProtectionTheStackNeverDeclared() {
        create("");
        protection(true);

        CfnStackWaits.updateStack(cloudFormation, stack, template("after", "", ""), "UPDATE_COMPLETE");

        assertTrue(protectedNow());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedUpdatePutsTheProtectionBack(boolean initial) {
        create(", \"DeletionProtectionEnabled\": " + initial);

        CfnStackWaits.updateStack(cloudFormation, stack, template("after", ", \"DeletionProtectionEnabled\": "
                + !initial, CfnStackWaits.failingResourceAfter("Orders")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(initial, protectedNow());
    }

    @Test
    void aCreateRollbackCannotDeleteAProtectedTable() {
        CfnStackWaits.createStack(cloudFormation, stack, template("before", ", \"DeletionProtectionEnabled\": true",
                CfnStackWaits.failingResourceAfter("Orders")), "ROLLBACK_FAILED");

        assertTrue(protectedNow(), "the table survives the failed rollback");
    }

    private void create(String properties) {
        CfnStackWaits.createStack(cloudFormation, stack, template("before", properties, ""), "CREATE_COMPLETE");
    }

    private String template(String revision, String properties, String laterResources) {
        return TEMPLATE.formatted(table, revision, properties, laterResources);
    }

    private boolean protectedNow() {
        return dynamoDb.describeTable(request -> request.tableName(table)).table().deletionProtectionEnabled();
    }

    private void protection(boolean enabled) {
        dynamoDb.updateTable(request -> request.tableName(table).deletionProtectionEnabled(enabled));
    }
}
