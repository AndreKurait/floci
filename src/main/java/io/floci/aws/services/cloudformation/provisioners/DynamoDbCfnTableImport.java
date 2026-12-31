package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The import that creates a table with an {@code ImportSourceSpecification} from objects in S3. Whoever the stack
 * operation acts as needs {@code dynamodb:ImportTable} and the permissions on the bucket the same request needs when it
 * is made directly.
 */
@ApplicationScoped
class DynamoDbCfnTableImport {

    private static final int ATTEMPTS = 6000;
    private static final long POLL_MILLIS = 100;

    private final DynamoDbOperations dynamoDb;
    private final CfnResourceAccess access;
    private final CfnOperationCaller operationCaller;

    @Inject
    DynamoDbCfnTableImport(DynamoDbOperations dynamoDb, CfnResourceAccess access, CfnOperationCaller operationCaller) {
        this.dynamoDb = dynamoDb;
        this.access = access;
        this.operationCaller = operationCaller;
    }

    /** Creates the table, whose items {@link #await} waits for, and returns the description of the import. */
    JsonNode start(Scope scope, JsonNode source, ObjectNode creationParameters) {
        // Nothing else that a template has there: a ClientToken gets the table of an earlier import as the answer.
        ObjectNode request = ((ObjectNode) source).deepCopy()
                .retain("S3BucketSource", "InputFormat", "InputFormatOptions", "InputCompressionType");
        request.set("TableCreationParameters", creationParameters);
        access.require("dynamodb:ImportTable", request, scope.region());
        return send(new Call(scope, Api.DYNAMODB, "ImportTable", request, operationCaller.caller(scope.region())));
    }

    void await(Scope scope, String importArn) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            JsonNode state = send(new Call(scope, Api.DYNAMODB, "DescribeImport",
                    JsonNodeFactory.instance.objectNode().put("ImportArn", importArn)));
            String status = JsonNodes.asText(state.path("ImportStatus"));
            if ("COMPLETED".equals(status)) {
                return;
            }
            if (!"IN_PROGRESS".equals(status)) {
                throw new AwsException("GeneralServiceException", "The import of the table ended as " + status + ": "
                        + JsonNodes.asText(state.path("FailureCode")) + ": "
                        + JsonNodes.asText(state.path("FailureMessage")), 400);
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AwsException("NotStabilized", "The import " + importArn + " did not finish.", 400);
    }

    /** The description of the import in the answer to {@code call}. */
    private JsonNode send(Call call) {
        try {
            return dynamoDb.execute(call).successBody().path("ImportTableDescription");
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
