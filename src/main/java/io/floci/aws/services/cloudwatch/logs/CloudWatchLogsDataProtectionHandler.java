package io.floci.aws.services.cloudwatch.logs;

import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code PutDataProtectionPolicy}, {@code GetDataProtectionPolicy} and {@code DeleteDataProtectionPolicy}: a log
 * group's own policy.
 */
final class CloudWatchLogsDataProtectionHandler {

    private final CloudWatchLogsService service;
    private final ObjectMapper mapper;

    CloudWatchLogsDataProtectionHandler(CloudWatchLogsService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    Response handle(String action, JsonNode request, String region) {
        String identifier = CloudWatchLogsTransformerHandler.identifier(request);
        ObjectNode response = mapper.createObjectNode();
        switch (action) {
            case "PutDataProtectionPolicy" -> {
                JsonNode document = request.get("policyDocument");
                if (document == null || !document.isString()) {
                    throw ParseJsonTransformer.invalid("policyDocument must be a JSON document in a string.");
                }
                write(response, identifier,
                        service.putDataProtectionPolicy(identifier, document.stringValue(), region));
            }
            case "GetDataProtectionPolicy" ->
                    write(response, identifier, service.getDataProtectionPolicy(identifier, region));
            case "DeleteDataProtectionPolicy" -> service.deleteDataProtectionPolicy(identifier, region);
            default -> throw new IllegalArgumentException("Unknown data protection action: " + action);
        }
        return Response.ok(response).build();
    }

    /** "The log group name or ARN that you specified in your request", and the policy where the group has one. */
    private static void write(ObjectNode response, String identifier,
                              CloudWatchLogsService.DataProtectionPolicy policy) {
        response.put("logGroupIdentifier", identifier);
        if (policy != null) {
            response.put("policyDocument", policy.policyDocument());
            response.put("lastUpdatedTime", policy.lastUpdatedTime());
        }
    }
}
