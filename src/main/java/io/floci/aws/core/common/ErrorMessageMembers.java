package io.floci.aws.core.common;

import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The member a service of the AWS JSON protocols has an error's message in, {@code message} or {@code Message}, which
 * differs between the services and between the errors of one. {@code aws/error-message-members.json} names the errors
 * with {@code Message}, as {@code tools/aws/regen_error_message_members.py} generates it from the answers AWS's
 * evaluation suite records and the services' models. The errors of a service without such a record stay as Floci has
 * them.
 */
final class ErrorMessageMembers {

    static final String RESOURCE_NAME = "aws/error-message-members.json";

    private static final String LOWER = "message";
    private static final String UPPER = "Message";
    private static final String VALIDATION = "ValidationException";
    /** What the framework's list of the members that fail their constraints starts with. */
    private static final Pattern CONSTRAINTS = Pattern.compile("\\d+ validation errors? detected");

    private static final Map<String, Service> SERVICES = VendoredResources.read(
            RESOURCE_NAME, "error message members", input -> read(JacksonConfig.jsonMapper().readTree(input)));

    private ErrorMessageMembers() {
    }

    /**
     * An error with its message in the member the service has it in.
     *
     * @param target       the request's {@code X-Amz-Target}, {@code <prefix>.<operation>}
     * @param entity       the error as Floci writes it
     * @param objectMapper the mapper that writes the answer
     * @return the error to send in its place, null when it stays as it is
     */
    static ObjectNode named(String target, Object entity, ObjectMapper objectMapper) {
        ObjectNode error = switch (entity) {
            case ObjectNode node -> node;
            case AwsErrorResponse written -> objectMapper.valueToTree(written);
            case AwsErrorResponseWithItem written -> objectMapper.valueToTree(written);
            case null, default -> null;
        };
        if (error == null || target == null || !error.hasNonNull(LOWER) || error.has(UPPER)) {
            return null;
        }
        Service service = SERVICES.get(target.substring(0, Math.max(0, target.lastIndexOf('.'))));
        String type = AwsRestJsonErrorHeaderFilter.errorType(error).orElse(null);
        if (service == null || type == null
                || !service.writesUpper(type, JsonNodes.asText(error.path(LOWER), ""))) {
            return null;
        }
        // In its place among the members, not behind an error's own.
        ObjectNode named = error.objectNode();
        for (Map.Entry<String, JsonNode> member : error.properties()) {
            named.set(LOWER.equals(member.getKey()) ? UPPER : member.getKey(), member.getValue());
        }
        return named;
    }

    /** {@link #named(String, Object, ObjectMapper)} for an answer whose body is written before it leaves. */
    static Response named(String target, Response response, ObjectMapper objectMapper) {
        ObjectNode named = response.getStatus() < 400 ? null : named(target, response.getEntity(), objectMapper);
        return named == null ? response : Response.fromResponse(response).entity(named).build();
    }

    static Map<String, Service> read(JsonNode document) {
        Map<String, Service> services = new HashMap<>();
        for (Map.Entry<String, JsonNode> service : document.path("services").properties()) {
            Set<String> errors = new HashSet<>();
            service.getValue().path(UPPER).forEach(error -> errors.add(error.asString("")));
            if (errors.isEmpty() || errors.contains("")) {
                throw new IllegalStateException("Malformed error message member table: " + service.getKey());
            }
            services.put(service.getKey(),
                    new Service(Set.copyOf(errors), UPPER.equals(service.getValue().path("constraints").asString(""))));
        }
        if (services.isEmpty()) {
            throw new IllegalStateException("Malformed error message member table: no service");
        }
        return Map.copyOf(services);
    }

    /**
     * @param errors      the errors with {@code Message}
     * @param constraints whether a ValidationException listing the members that fail their constraints has it too
     */
    record Service(Set<String> errors, boolean constraints) {

        boolean writesUpper(String type, String message) {
            return VALIDATION.equals(type) && CONSTRAINTS.matcher(message).lookingAt()
                    ? constraints : errors.contains(type);
        }
    }
}
