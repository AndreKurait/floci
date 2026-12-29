package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsProtocolClaimFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.JsonResponseBytes;
import io.floci.aws.core.common.ProtocolClaim;
import io.floci.aws.core.common.ServiceProtocol;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Writes an error of SQS's JSON protocol as AWS does, whoever refuses the request. Its {@code __type} is the whole
 * shape ID: {@code com.amazonaws.sqs#} before an error of the SQS model, {@code com.amazon.coral.service#} before one
 * of the service framework, whose name there isn't its Query code. The framework's refusals of a body it cannot read
 * and of a caller without the right have their text in {@code Message}, the others in {@code message}.
 *
 * <p>An error AWS's model and evaluation suite don't have keeps its name as it is. The callers inside Floci never come
 * here: they read the short name.
 */
@Provider
public class SqsErrorBodyFilter implements ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(SqsErrorBodyFilter.class);

    private static final MediaType AWS_JSON_1_0 = MediaType.valueOf("application/x-amz-json-1.0");
    private static final String QUERY_ERROR_HEADER = "x-amzn-query-error";
    private static final String MODEL_NAMESPACE = "com.amazonaws.sqs#";
    private static final String FRAMEWORK_NAMESPACE = "com.amazon.coral.service#";

    /** The errors of the SQS model. */
    private static final Set<String> MODELED = Set.of("BatchEntryIdsNotDistinct", "BatchRequestTooLong",
            "EmptyBatchRequest", "InvalidAddress", "InvalidAttributeName", "InvalidAttributeValue",
            "InvalidBatchEntryId", "InvalidIdFormat", "InvalidMessageContents", "InvalidSecurity", "KmsAccessDenied",
            "KmsDisabled", "KmsInvalidKeyUsage", "KmsInvalidState", "KmsNotFound", "KmsOptInRequired", "KmsThrottled",
            "MessageNotInflight", "OverLimit", "PurgeQueueInProgress", "QueueDeletedRecently", "QueueDoesNotExist",
            "QueueNameExists", "ReceiptHandleIsInvalid", "RequestThrottled", "ResourceNotFoundException",
            "TooManyEntriesInBatchRequest", "UnsupportedOperation");

    /** The framework's errors, by the name Floci has for them. */
    private static final Map<String, FrameworkError> FRAMEWORK = Map.of(
            "InvalidParameterValue", new FrameworkError("InvalidParameterValueException", null),
            "MissingParameter", new FrameworkError("MissingRequiredParameterException", null),
            "SerializationException", new FrameworkError("SerializationException", "MalformedInput"),
            "AccessDeniedException", new FrameworkError("AccessDeniedException", "AccessDenied"));

    private final ObjectMapper objectMapper;

    @Inject
    public SqsErrorBodyFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (response.getStatus() < 400 || !isSqsJson(request)) {
            return;
        }
        ObjectNode error = errorBody(response.getEntity());
        if (error == null) {
            return;
        }
        String type = JsonNodes.asText(error.path("__type"));
        String name = type.substring(type.lastIndexOf('#') + 1);
        FrameworkError framework = FRAMEWORK.get(name);
        if (framework != null) {
            error.put("__type", FRAMEWORK_NAMESPACE + framework.name());
            if (framework.queryCode() != null) {
                response.getHeaders().putSingle(QUERY_ERROR_HEADER, framework.queryCode() + ";Sender");
                if (error.has("message")) {
                    error.set("Message", error.remove("message"));
                }
            } else if (!response.getHeaders().containsKey(QUERY_ERROR_HEADER)) {
                // A filter that refuses for every service leaves it out. The SDKs read the error's code from it.
                response.getHeaders().putSingle(QUERY_ERROR_HEADER, name + ";Sender");
            }
        } else if (MODELED.contains(type)) {
            error.put("__type", MODEL_NAMESPACE + type);
        }
        // As bytes, so that the answer has a Content-Length.
        byte[] body = JsonResponseBytes.serializeOrNull(error, objectMapper, LOG, "Failed to serialize an SQS error");
        if (body != null) {
            response.setEntity(body, null, AWS_JSON_1_0);
        }
    }

    private static boolean isSqsJson(ContainerRequestContext request) {
        return request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                && claim.service() != null && "sqs".equals(claim.service().externalKey())
                && claim.protocol().legacy() == ServiceProtocol.JSON;
    }

    /** A copy of an error's body, null for a body that names no error. */
    private ObjectNode errorBody(Object entity) {
        if (!(entity instanceof AwsErrorResponse) && !(entity instanceof ObjectNode)) {
            return null;
        }
        return objectMapper.valueToTree(entity) instanceof ObjectNode body && body.path("__type").isString()
                ? body.deepCopy() : null;
    }

    /**
     * @param name      the error's name in the framework's namespace
     * @param queryCode the Query code of its header where that isn't the name Floci has, else null
     */
    private record FrameworkError(String name, String queryCode) {
    }
}
