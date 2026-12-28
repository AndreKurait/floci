package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Pagination;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class AthenaPreparedStatementHandler {

    private final AthenaPreparedStatementService service;

    AthenaPreparedStatementHandler(AthenaPreparedStatementService service) {
        this.service = service;
    }

    Response handle(String action, JsonNode request, String region) {
        if (request == null || !request.isObject()) {
            throw invalid("Request must be a JSON object.");
        }
        String workGroup = text(request, "WorkGroup", true);
        return switch (action) {
            case "CreatePreparedStatement" -> {
                service.create(region, workGroup, text(request, "StatementName", true),
                        text(request, "QueryStatement", true), text(request, "Description", false));
                yield Response.ok(Map.of()).build();
            }
            case "GetPreparedStatement" -> Response.ok(Map.of("PreparedStatement",
                    service.get(region, workGroup, text(request, "StatementName", true)))).build();
            case "UpdatePreparedStatement" -> {
                service.update(region, workGroup, text(request, "StatementName", true),
                        text(request, "QueryStatement", true), text(request, "Description", false));
                yield Response.ok(Map.of()).build();
            }
            case "DeletePreparedStatement" -> {
                service.delete(region, workGroup, text(request, "StatementName", true));
                yield Response.ok(Map.of()).build();
            }
            case "BatchGetPreparedStatement" -> {
                JsonNode values = request.get("PreparedStatementNames");
                if (values == null || !values.isArray()) {
                    throw invalid("PreparedStatementNames must be an array of strings.");
                }
                List<String> names = new ArrayList<>();
                for (JsonNode value : values) {
                    if (!value.isString()) {
                        throw invalid("PreparedStatementNames must contain only strings.");
                    }
                    names.add(value.stringValue());
                }
                AthenaPreparedStatementService.BatchResult result = service.batchGet(region, workGroup, names);
                yield Response.ok(Map.of("PreparedStatements", result.statements(),
                        "UnprocessedPreparedStatementNames", result.missing().stream().map(name -> Map.of(
                                "StatementName", name, "ErrorCode", "STATEMENTNAME_NOT_FOUND",
                                "ErrorMessage", "PreparedStatement " + name + " was not found")).toList())).build();
            }
            case "ListPreparedStatements" -> Response.ok(service.list(region, workGroup,
                    Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException"),
                    text(request, "NextToken", false))).build();
            default -> throw invalid("Unsupported prepared-statement operation.");
        };
    }

    private static String text(JsonNode request, String name, boolean required) {
        JsonNode value = request.get(name);
        if (value == null || value.isNull()) {
            if (required) {
                throw invalid(name + " is required.");
            }
            return null;
        }
        if (!value.isString()) {
            throw invalid(name + " must be a string.");
        }
        return value.stringValue();
    }

    private static AwsException invalid(String message) {
        return AthenaErrors.invalidInput(message);
    }
}
