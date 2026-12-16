package io.floci.aws.testing;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;

import java.util.Map;

/**
 * The public DynamoDB operations a CloudFormation provisioner test needs, served by an engine's table seam: a
 * {@code DeleteTable} deletes the table there, and any other operation fails the test, so one a test did not
 * expect is not silently answered.
 */
public final class DynamoDbWireDeletes {

    private DynamoDbWireDeletes() {
    }

    public static DynamoDbOperations through(DynamoDbTableAccess tables) {
        return call -> {
            if (!"DeleteTable".equals(call.action())) {
                throw new AssertionError("Unexpected DynamoDB wire operation: " + call.action());
            }
            tables.deleteTable(call.scope(), JsonNodes.asText(call.body().path("TableName")));
            return new Reply(200, null, Map.of());
        };
    }
}
