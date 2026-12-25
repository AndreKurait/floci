package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.regex.Pattern;

/**
 * {@code PutDataProtectionPolicy}, {@code GetDataProtectionPolicy} and {@code DeleteDataProtectionPolicy}: a log
 * group's own policy.
 */
final class CloudWatchLogsDataProtectionHandler {

    private static final int MAX_IDENTIFIER = 2048;
    private static final int MAX_NAME = 512;
    private static final Pattern IDENTIFIER = Pattern.compile("[\\w#+=/:,.@-]*");

    private final CloudWatchLogsService service;
    private final ObjectMapper mapper;

    CloudWatchLogsDataProtectionHandler(CloudWatchLogsService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    Response handle(String action, JsonNode request, String region) {
        String identifier = identifier(request);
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

    private static String identifier(JsonNode request) {
        String identifier = JsonNodes.asText(request.path("logGroupIdentifier"), "");
        if (!IDENTIFIER.matcher(identifier).matches()) {
            throw new AwsException("ValidationException", "1 validation error detected: Value at 'logGroupIdentifier' "
                    + "failed to satisfy constraint: Member must satisfy regular expression pattern: " + IDENTIFIER,
                    400);
        }
        boolean arn = AwsArnUtils.looksLikeArn(identifier);
        if (arn && identifier.length() > MAX_IDENTIFIER) {
            throw new AwsException("ValidationException", "Could not parse value as a valid ARN.", 400);
        }
        if (!arn && identifier.length() > MAX_NAME) {
            throw ParseJsonTransformer.invalid("Invalid LogGroup or LogStream, both must have length less than or "
                    + "equal to " + MAX_NAME + ".");
        }
        return CloudWatchLogsTransformerHandler.identifier(request);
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
