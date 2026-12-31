package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.bedrock.BedrockResourceType;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrockruntime.backend.InvokeModelResult;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Invokes the model for one record of a batch inference job, as the same request made to Bedrock Runtime is: checked
 * alike, and answered by the backend that answers it.
 */
@ApplicationScoped
public class BatchModelInvoker {

    // A cross-Region profile's id is its geography, such as us, apac or global, before the id of a model, which begins
    // with its provider: us.amazon.nova-micro-v1:0.
    private static final Pattern CROSS_REGION_PROFILE =
            Pattern.compile("(?:[a-z]{2}|us-gov|apac|global)\\.[a-z0-9-]+\\.");

    private static final InvokeModelGuard.Headers NO_GUARDRAIL = new InvokeModelGuard.Headers(null, null, null, null);

    private final BedrockRuntimeService runtime;
    private final BedrockService bedrock;
    private final ServiceRoleRequestAuthorizer roleRequests;
    private final ObjectMapper objectMapper;

    @Inject
    public BatchModelInvoker(BedrockRuntimeService runtime, BedrockService bedrock,
                             ServiceRoleRequestAuthorizer roleRequests, ObjectMapper objectMapper) {
        this.runtime = runtime;
        this.bedrock = bedrock;
        this.roleRequests = roleRequests;
        this.objectMapper = objectMapper;
    }

    /** A model's answer to one record: its response body and the tokens it reported. */
    public record Answer(JsonNode output, long inputTokens, long outputTokens) {
    }

    /**
     * Why {@code role} may not invoke {@code modelId}, or empty when it may. The user guide
     * (https://docs.aws.amazon.com/bedrock/latest/userguide/batch-iam-sr.html) has a job's role allowed
     * {@code bedrock:InvokeModel} for an inference profile, on it and the models it routes to. For a model it names no
     * permission, so none is asked for.
     */
    public Optional<String> refusal(ServiceRole role, String modelId, String region) {
        return inferenceProfile(modelId, role.accountId(), region)
                .flatMap(profile -> roleRequests.refusal(role, "bedrock:InvokeModel",
                        JsonNodeFactory.instance.objectNode().put("modelId", profile), role.accountId(), region));
    }

    /**
     * The inference profile {@code modelId} names, or empty for a model. The runtime takes any identifier, so a
     * profile Floci does not hold counts too: by its ARN, as of another Region, or by the id of a cross-Region one,
     * which is then named by its ARN.
     */
    private Optional<String> inferenceProfile(String modelId, String account, String region) {
        Optional<String> resource = AwsArnUtils.resourceIfArnFor(modelId, "bedrock");
        if (resource.isPresent()) {
            return resource.filter(named -> named.startsWith(BedrockResourceType.INFERENCE_PROFILE.prefix())
                    || named.startsWith(BedrockResourceType.APPLICATION_INFERENCE_PROFILE.prefix()))
                    .map(named -> modelId);
        }
        if (bedrock.heldProfile(modelId, region).isPresent()) {
            return Optional.of(modelId);
        }
        return CROSS_REGION_PROFILE.matcher(modelId).lookingAt() ? Optional.of(AwsArnUtils.Arn.of("bedrock", region,
                account, BedrockResourceType.INFERENCE_PROFILE.prefix() + modelId).toString()) : Optional.empty();
    }

    /** Answers {@code input}, the body of an InvokeModel request. */
    public Answer invokeModel(String modelId, ObjectNode input, String region) {
        InvokeModelResult result = runtime.buildInvokeModelResponse(modelId, objectMapper.writeValueAsBytes(input),
                NO_GUARDRAIL, () -> region);
        JsonNode output;
        try {
            output = objectMapper.readTree(result.body());
        } catch (JacksonException e) {
            throw new AwsException("ModelErrorException", "The model's response is not JSON.", 424);
        }
        return new Answer(output, result.metrics().inputTokenCount(), result.metrics().outputTokenCount());
    }

    /** Answers {@code input}, the body of a Converse request, whose guardrail is applied for {@code role}. */
    public Answer converse(ServiceRole role, String modelId, ObjectNode input, String region) {
        BedrockRuntimeController.validateMessages(input);
        ConverseToolValidator.validate(input);
        ObjectNode output = runtime.buildConverseResponse(modelId, input, region,
                Caller.role(role.arn()));
        JsonNode usage = output.path("usage");
        return new Answer(output, usage.path("inputTokens").asLong(0), usage.path("outputTokens").asLong(0));
    }
}
