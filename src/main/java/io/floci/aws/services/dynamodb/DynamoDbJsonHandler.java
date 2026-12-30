package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Api;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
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

    private static final String NAMESPACE = "dynamodb";
    private static final Set<String> CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST = Set.of("CreateTable", "DeleteTable",
            "DescribeTable", "UpdateTable", "DescribeTimeToLive", "UpdateTimeToLive", "DescribeContinuousBackups",
            "UpdateContinuousBackups", "DescribeContributorInsights", "UpdateContributorInsights",
            "ListContributorInsights", "CreateBackup", "ListBackups", "DescribeKinesisStreamingDestination",
            "EnableKinesisStreamingDestination", "DisableKinesisStreamingDestination",
            "UpdateKinesisStreamingDestination");
    private static final Set<String> REPLICA_AUTO_SCALING_CALLS =
            Set.of("DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling");

    private final DynamoDbOperations operations;
    private final RegionResolver regionResolver;
    private final DynamoDbTableKeyAuthorizer tableKeys;
    private final DynamoDbRequestMetrics metrics;
    private final CreatedServiceLinkedRoles createdRoles;
    private final DynamoDbCallerAccess callerAccess;

    @Inject
    public DynamoDbJsonHandler(DynamoDbOperations operations, RegionResolver regionResolver,
                               DynamoDbTableKeyAuthorizer tableKeys, DynamoDbRequestMetrics metrics,
                               CreatedServiceLinkedRoles createdRoles, DynamoDbCallerAccess callerAccess) {
        this.operations = operations;
        this.regionResolver = regionResolver;
        this.tableKeys = tableKeys;
        this.metrics = metrics;
        this.createdRoles = createdRoles;
        this.callerAccess = callerAccess;
    }

    /** For this package's tests, whose requests name no caller: IAM enforcement refuses them the KMS key of a table. */
    Response handle(String action, JsonNode request, String region) throws Exception {
        return handle(action, request, region, Caller.signer(null));
    }

    /**
     * Serves a request of {@code caller}'s: its signer, or the role another service makes it as. The operation has
     * DynamoDB create each service-linked role it creates when the account has none yet
     * ({@link CreatedServiceLinkedRoles}): for the request of its signer decided before the operation runs, and refused
     * with {@code AccessDeniedException} where the signer may not have it made; the service that makes a request as a
     * role decided beforehand what the role needs for it ({@code RoleResourceAccessAuthorizer}). The role is made once
     * the operation succeeds. A role is the caller the operation reads and writes Amazon S3 as while it runs
     * ({@link DynamoDbCallerAccess#asRole}): an import's source, an export's destination.
     */
    public Response handle(String action, JsonNode input, String region, Caller caller) throws Exception {
        Call call = new Call(scope(region), Api.DYNAMODB, action, read(action, input), caller);
        return toResponse(caller instanceof Caller.Role role
                ? callerAccess.asRole(role.roleArn(), call.scope().region(), () -> observed(call)) : observed(call));
    }

    /**
     * As {@link #handle(String, JsonNode, String, Caller)}, for an operation another service calls as the role
     * {@code roleArn} it acts as.
     */
    public Response handleAsRole(String action, JsonNode input, String region, String roleArn) throws Exception {
        return handle(action, input, region, Caller.role(roleArn));
    }

    private Reply observed(Call call) throws Exception {
        return metrics.observing(this::serve).execute(call);
    }

    private Reply serve(Call call) throws Exception {
        String action = call.action();
        JsonNode request = call.body();
        Scope scope = call.scope();
        boolean refusesAnotherAccount = CALLS_REFUSING_ANOTHER_ACCOUNT_FIRST.contains(action);
        if (request != null && (refusesAnotherAccount || REPLICA_AUTO_SCALING_CALLS.contains(action))) {
            String table = request.hasNonNull("TableName") ? JsonNodes.asText(request.get("TableName")) : null;
            if (refusesAnotherAccount) {
                DynamoDbTableNames.requireTableCallAccount(table, scope.accountId());
            }
            DynamoDbTableNames.requireTableCallArn(table, scope.region(),
                    regionResolver.partitionForRegion(scope.region()));
            DynamoDbTableNames.requireTableCallName(table);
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
        String operation = operation(action);
        if (!(call.caller() instanceof Caller.Role)) {
            createdRoles.refusal(operation, request).ifPresent(refusal -> {
                throw new AwsException("AccessDeniedException", refusal, 400);
            });
        }
        Reply reply = tableKeys.checking(operations, call.caller()).execute(call);
        if (reply.status() / 100 == 2) {
            createdRoles.create(operation, request);
        }
        return reply;
    }

    /**
     * The operation a request for {@code action} is, as {@code <namespace>:<Operation>}, by which the generated IAM
     * tables read it: the name {@link #handle} gives its own request, for a service sending one through it.
     */
    public static String operation(String action) {
        return NAMESPACE + ":" + action;
    }

    public Response handleLegacy(String action, JsonNode request, String region, String authorization)
            throws Exception {
        return toResponse(new DynamoDbLegacyProtocol(
                metrics.observing(tableKeys.checking(operations, Caller.signer(authorization))),
                scope(region)).execute(action, read(action, request)));
    }

    /** The request as DynamoDB reads it, for the checks that run before the backend and for DynamoDB Local. */
    private static JsonNode read(String action, JsonNode request) {
        return DynamoDbRequestShapes.withoutNullMembers(action, DynamoDbLoneSurrogates.replace(request));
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
