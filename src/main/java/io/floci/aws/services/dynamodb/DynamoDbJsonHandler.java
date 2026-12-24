package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The public DynamoDB entry point used by the JSON and CBOR controllers, API Gateway AWS
 * integrations, AppSync and Step Functions. It resolves the caller's account and region and
 * dispatches through the selected backend, once the caller may use the AWS KMS keys the call needs
 * ({@link DynamoDbTableKeyAuthorizer}). CRC32, JSON 1.0 and CBOR conversion stay in the controllers.
 */
@ApplicationScoped
public class DynamoDbJsonHandler {

    private static final Set<String> CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST = Set.of("CreateTable", "DeleteTable",
            "DescribeTable", "UpdateTable", "DescribeTimeToLive", "UpdateTimeToLive", "DescribeContinuousBackups",
            "UpdateContinuousBackups", "DescribeContributorInsights", "UpdateContributorInsights",
            "ListContributorInsights", "CreateBackup", "ListBackups", "DescribeKinesisStreamingDestination",
            "EnableKinesisStreamingDestination", "DisableKinesisStreamingDestination",
            "UpdateKinesisStreamingDestination");

    private final DynamoDbOperations operations;
    private final RegionResolver regionResolver;
    private final DynamoDbTableKeyAuthorizer tableKeys;
    private final DynamoDbRequestMetrics metrics;

    @Inject
    public DynamoDbJsonHandler(DynamoDbOperations operations, RegionResolver regionResolver,
                               DynamoDbTableKeyAuthorizer tableKeys, DynamoDbRequestMetrics metrics) {
        this.operations = operations;
        this.regionResolver = regionResolver;
        this.tableKeys = tableKeys;
        this.metrics = metrics;
    }

    /** For this package's tests, whose requests name no caller: IAM enforcement refuses them the KMS key of a table. */
    Response handle(String action, JsonNode request, String region) throws Exception {
        return handle(action, request, region, Caller.signer(null));
    }

    /**
     * Refuses the role {@code roleArn} a request it may not use the table's KMS key for, as {@link #handle} does,
     * for a service that makes the request through the engine's typed operations.
     */
    public void requireTableKeys(String action, JsonNode request, String region, String roleArn) throws Exception {
        tableKeys.admit(operations, Caller.role(roleArn), new Call(scope(region), Api.DYNAMODB, action, request));
    }

    /** Serves a request of {@code caller}'s: its signer, or the role another service makes it as. */
    public Response handle(String action, JsonNode input, String region, Caller caller) throws Exception {
        return toResponse(metrics.observing(this::serve).execute(new Call(scope(region), Api.DYNAMODB, action,
                read(input), caller)));
    }

    private Reply serve(Call call) throws Exception {
        String action = call.action();
        JsonNode request = call.body();
        Scope scope = call.scope();
        if (CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST.contains(action) && request != null) {
            DynamoDbTableNames.requireTableCallArn(JsonNodes.asText(request.path("TableName"), null),
                    scope.region(), regionResolver.partitionForRegion(scope.region()), scope.accountId());
        }
        // Null writes make DynamoDB check the account ahead of the request's other faults.
        if ("BatchWriteItem".equals(action) && request != null
                && DynamoDbBatchRequestItems.holdsNullWrites(request.path("RequestItems"))) {
            Collection<String> tables = request.path("RequestItems").propertyNames();
            DynamoDbTableNames.requireOneAccount(tables, scope.accountId());
            for (String table : tables) {
                DynamoDbTableNames.requireCallerAccount(table, scope.accountId());
            }
        }
        return tableKeys.checking(operations, call.caller()).execute(call);
    }

    public Response handleLegacy(String action, JsonNode request, String region, String authorization)
            throws Exception {
        return toResponse(new DynamoDbLegacyProtocol(
                metrics.observing(tableKeys.checking(operations, Caller.signer(authorization))),
                scope(region)).execute(action, read(request)));
    }

    private static JsonNode read(JsonNode request) {
        return DynamoDbNullMembers.drop(DynamoDbLoneSurrogates.replace(request));
    }

    private Scope scope(String region) {
        return new Scope(regionResolver.getAccountId(), region != null ? region : regionResolver.getDefaultRegion());
    }

    static Response toResponse(Reply reply) {
        Response.ResponseBuilder builder = Response.status(reply.status()).entity(reply.body());
        for (Map.Entry<String, List<String>> header : reply.headers().entrySet()) {
            for (String value : header.getValue()) {
                builder.header(header.getKey(), value);
            }
        }
        return builder.build();
    }
}
