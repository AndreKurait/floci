package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess.KeyUse;
import io.floci.aws.services.sagemaker.SageMakerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions SageMaker's models, endpoint configurations and endpoints. {@code Ref} is the ARN of each. A stack waits
 * until an endpoint is {@code InService}, and fails when its container does not start.
 */
@ApplicationScoped
public class SageMakerCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String MODEL = "AWS::SageMaker::Model";
    private static final String CONFIG = "AWS::SageMaker::EndpointConfig";
    private static final String ENDPOINT = "AWS::SageMaker::Endpoint";

    private static final int NAME_MAX = 63;
    private static final Duration STARTUP = Duration.ofMinutes(30);

    private final SageMakerService sageMaker;
    private final SageMakerKeyAccess keys;
    private final CfnOperationCaller operationCaller;

    @Inject
    public SageMakerCfnProvisioner(SageMakerService sageMaker, SageMakerKeyAccess keys,
                                   CfnOperationCaller operationCaller) {
        this.sageMaker = sageMaker;
        this.keys = keys;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(MODEL, CONFIG, ENDPOINT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case MODEL -> model(r, values, tags, creates, ctx);
            case CONFIG -> endpointConfig(r, values, tags, creates, ctx);
            case ENDPOINT -> endpoint(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void model(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = take(values, "PrimaryContainer", "Containers", "InferenceExecutionConfig",
                    "ExecutionRoleArn", "VpcConfig", "EnableNetworkIsolation");
            request.put("ModelName", name(r, text(values, "ModelName"), ctx)).set("Tags", list(tags));
            r.setPhysicalId(text(sageMaker.createModel(request, ctx.region()), "ModelArn"));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> { });
        }
        r.getAttributes().put("ModelArn", r.getPhysicalId());
        r.getAttributes().put("ModelName", AwsArnUtils.afterLastSlash(r.getPhysicalId()));
    }

    private void endpointConfig(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                                ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = take(values, "ProductionVariants", "ShadowProductionVariants", "DataCaptureConfig",
                    "KmsKeyId", "AsyncInferenceConfig", "ExplainerConfig", "ExecutionRoleArn", "VpcConfig",
                    "EnableNetworkIsolation", "MetricsConfig");
            request.put("EndpointConfigName", name(r, text(values, "EndpointConfigName"), ctx)).set("Tags", list(tags));
            r.setPhysicalId(text(sageMaker.createEndpointConfig(request, ctx.region()), "EndpointConfigArn"));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> { });
        }
        r.getAttributes().put("EndpointConfigArn", r.getPhysicalId());
        r.getAttributes().put("EndpointConfigName", AwsArnUtils.afterLastSlash(r.getPhysicalId()));
    }

    private void endpoint(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        ObjectNode request = take(values, "EndpointConfigName");
        if (creates) {
            request.put("EndpointName", name(r, text(values, "EndpointName"), ctx)).set("Tags", list(tags));
            r.setPhysicalId(text(sageMaker.createEndpoint(request, ctx.region(), keyUse("CreateEndpoint", ctx)),
                    "EndpointArn"));
            awaitInService(r.getPhysicalId(), ctx.region());
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> converge(r.getPhysicalId(), request, ctx.region(),
                    keyUse("UpdateEndpoint", ctx)));
        }
        r.getAttributes().put("EndpointArn", r.getPhysicalId());
        r.getAttributes().put("EndpointName", AwsArnUtils.afterLastSlash(r.getPhysicalId()));
    }

    /** Whoever the stack acts as is asked for the key of an endpoint's volumes, but where a rollback puts one back. */
    private KeyUse keyUse(String operation, ProvisionContext ctx) {
        return ctx.restoresPrevious() ? KeyUse.UNASKED : keys.by(operationCaller.caller(ctx.region()), operation);
    }

    private static String name(StackResource r, String declared, ProvisionContext ctx) {
        return declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
    }

    /** Starts the endpoint's container again when it is to run another configuration, or does not run. */
    private void converge(String arn, JsonNode wanted, String region, KeyUse keyUse) {
        JsonNode endpoint = describe(arn, region);
        String config = text(wanted, "EndpointConfigName");
        if (!config.equals(text(endpoint, "EndpointConfigName"))
                || !"InService".equals(text(endpoint, "EndpointStatus"))) {
            sageMaker.updateEndpoint(named("EndpointName", arn).put("EndpointConfigName", config), region, keyUse);
            awaitInService(arn, region);
        }
    }

    private void awaitInService(String arn, String region) {
        Instant deadline = Instant.now().plus(STARTUP);
        JsonNode endpoint = describe(arn, region);
        while (!"InService".equals(text(endpoint, "EndpointStatus"))) {
            if ("Failed".equals(text(endpoint, "EndpointStatus")) || Instant.now().isAfter(deadline)) {
                throw new AwsException("NotStabilized", "The endpoint " + arn + " did not start: "
                        + Objects.requireNonNullElse(text(endpoint, "FailureReason"), "it is not InService yet"), 400);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the endpoint " + arn, e);
            }
            endpoint = describe(arn, region);
        }
    }

    private JsonNode describe(String arn, String region) {
        return sageMaker.describeEndpoint(named("EndpointName", arn), region);
    }

    private static ObjectNode named(String member, String arn) {
        return MAPPER.createObjectNode().put(member, AwsArnUtils.afterLastSlash(arn));
    }

    private static ArrayNode list(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    /** The only {@code ValidationException} of these deletes is the one for a resource that is not there. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case MODEL -> sageMaker.deleteModel(named("ModelName", physicalId), region);
                case CONFIG -> sageMaker.deleteEndpointConfig(named("EndpointConfigName", physicalId), region);
                default -> sageMaker.deleteEndpoint(named("EndpointName", physicalId), region);
            }
        }, "ValidationException");
    }

    /** Only tags of a model or an endpoint configuration change where it is. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        return ENDPOINT.equals(resourceType) ? describe(physicalId, region) : Map.of();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (ENDPOINT.equals(resourceType)) {
            converge(physicalId, held, region, KeyUse.UNASKED);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return sageMaker.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        request.set("Tags", list(tags));
        sageMaker.addTags(request);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        request.set("TagKeys", MAPPER.valueToTree(keys));
        sageMaker.deleteTags(request);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
