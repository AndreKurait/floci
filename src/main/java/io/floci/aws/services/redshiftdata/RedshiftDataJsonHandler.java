package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class RedshiftDataJsonHandler {

    private final RedshiftDataService service;

    @Inject
    public RedshiftDataJsonHandler(RedshiftDataService service) {
        this.service = service;
    }

    /** The workgroups and session targets the service finds for a request {@code caller} makes. */
    public StoredResourceArns storedResourceArns(Caller caller) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return service.namespace();
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return service.find(type, names, region);
            }

            @Override
            public Optional<String> recorded(String found, String member) {
                return service.recorded(found, member);
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return service.through(member, value, region, caller);
            }
        };
    }

    /**
     * @param caller who makes the request, its signer or the role a service makes it as: the secret is read as it, and
     *               the database user AWS derives from an IAM identity, the statements and the sessions are its own
     */
    public Response handle(String action, JsonNode request, String region, Caller caller) {
        return switch (action) {
            case "ExecuteStatement" -> Response.ok(service.executeStatement(request, region, caller)).build();
            case "BatchExecuteStatement" -> Response.ok(service.batchExecuteStatement(request, region, caller)).build();
            case "DescribeStatement" -> Response.ok(service.describeStatement(request, caller)).build();
            case "GetStatementResult" -> Response.ok(service.getStatementResult(request, caller)).build();
            case "GetStatementResultV2" -> Response.ok(service.getStatementResultV2(request, caller)).build();
            case "ListStatements" -> Response.ok(service.listStatements(request, caller)).build();
            case "ListSessions" -> Response.ok(service.listSessions(request, region, caller)).build();
            case "CancelStatement" -> Response.ok(service.cancelStatement(request, caller)).build();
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
