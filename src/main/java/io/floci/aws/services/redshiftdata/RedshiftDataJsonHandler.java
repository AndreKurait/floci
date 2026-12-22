package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

@ApplicationScoped
public class RedshiftDataJsonHandler {

    private final RedshiftDataService service;

    @Inject
    public RedshiftDataJsonHandler(RedshiftDataService service) {
        this.service = service;
    }

    /** The workgroups and session targets the service finds, for a caller naming the resources of a request. */
    public StoredResourceArns storedResourceArns() {
        return service;
    }

    /** @param caller who makes the request, its signer or the role a service makes it as: the secret is read as it */
    public Response handle(String action, JsonNode request, String region, Caller caller) {
        return switch (action) {
            case "ExecuteStatement" -> Response.ok(service.executeStatement(request, region, caller)).build();
            case "BatchExecuteStatement" -> Response.ok(service.batchExecuteStatement(request, region, caller)).build();
            case "DescribeStatement" -> Response.ok(service.describeStatement(request)).build();
            case "GetStatementResult" -> Response.ok(service.getStatementResult(request)).build();
            case "GetStatementResultV2" -> Response.ok(service.getStatementResultV2(request)).build();
            case "ListStatements" -> Response.ok(service.listStatements(request)).build();
            case "ListSessions" -> Response.ok(service.listSessions(request, region)).build();
            case "CancelStatement" -> Response.ok(service.cancelStatement(request)).build();
            case "ListDatabases" -> Response.ok(service.listDatabases(request, region, caller)).build();
            case "ListSchemas" -> Response.ok(service.listSchemas(request, region, caller)).build();
            case "ListTables" -> Response.ok(service.listTables(request, region, caller)).build();
            case "DescribeTable" -> Response.ok(service.describeTable(request, region, caller)).build();
            case "ExecuteSql", "BatchExecuteSql" -> throw new AwsException("ValidationException",
                    action + " is a deprecated operation and is not supported.", 400);
            default -> throw new AwsException("ValidationException",
                    "Operation " + action + " is not supported by the Floci Redshift Data API.", 400);
        };
    }
}
