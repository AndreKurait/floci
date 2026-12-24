package io.floci.aws.services.cloudwatch.logs;

import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** {@code PutIndexPolicy}, {@code DescribeIndexPolicies} and {@code DeleteIndexPolicy}: a log group's own policy. */
final class CloudWatchLogsIndexPolicyHandler {
    private static final String LOG_GROUP_SOURCE = "LOG_GROUP";

    private final CloudWatchLogsService service;
    private final ObjectMapper mapper;

    CloudWatchLogsIndexPolicyHandler(CloudWatchLogsService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "PutIndexPolicy" -> {
                JsonNode document = request.get("policyDocument");
                if (document == null || !document.isString()) {
                    throw ParseJsonTransformer.invalid("policyDocument must be a JSON document in a string.");
                }
                CloudWatchLogsService.IndexPolicy policy = service.putIndexPolicy(
                        CloudWatchLogsTransformerHandler.identifier(request), document.stringValue(), region);
                ObjectNode response = mapper.createObjectNode();
                write(response.putObject("indexPolicy"), policy);
                yield Response.ok(response).build();
            }
            case "DescribeIndexPolicies" -> {
                ObjectNode response = mapper.createObjectNode();
                ArrayNode policies = response.putArray("indexPolicies");
                for (CloudWatchLogsService.IndexPolicy policy
                        : service.describeIndexPolicies(describedIdentifier(request), region)) {
                    write(policies.addObject(), policy);
                }
                yield Response.ok(response).build();
            }
            case "DeleteIndexPolicy" -> {
                service.deleteIndexPolicy(CloudWatchLogsTransformerHandler.identifier(request), region);
                yield Response.ok(mapper.createObjectNode()).build();
            }
            default -> throw new IllegalArgumentException("Unknown index policy action: " + action);
        };
    }

    private static void write(ObjectNode node, CloudWatchLogsService.IndexPolicy policy) {
        node.put("logGroupIdentifier", policy.logGroupArn());
        node.put("lastUpdateTime", policy.lastUpdateTime());
        node.put("policyDocument", policy.policyDocument());
        node.put("source", LOG_GROUP_SOURCE);
    }

    /** {@code DescribeIndexPolicies} names exactly one log group. */
    private static String describedIdentifier(JsonNode request) {
        JsonNode identifiers = request.get("logGroupIdentifiers");
        if (identifiers == null || !identifiers.isArray() || identifiers.size() != 1) {
            throw ParseJsonTransformer.invalid("logGroupIdentifiers must name exactly one log group.");
        }
        JsonNode identifier = identifiers.get(0);
        if (!identifier.isString() || identifier.stringValue().isEmpty() || identifier.stringValue().length() > 2048) {
            throw ParseJsonTransformer.invalid("logGroupIdentifiers must name a log group by name or ARN.");
        }
        return identifier.stringValue();
    }
}
