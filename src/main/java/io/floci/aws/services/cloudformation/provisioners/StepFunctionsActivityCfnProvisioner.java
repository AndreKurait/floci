package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Provisions activities through the same store and worker callbacks as the Step Functions API. */
@ApplicationScoped
public class StepFunctionsActivityCfnProvisioner implements CfnResourceProvisioner {
    private static final String TYPE = "AWS::StepFunctions::Activity";
    private static final String TAG_SNAPSHOT = "__FlociStepFunctionsActivityTags";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StepFunctionsService stepFunctions;

    public StepFunctionsActivityCfnProvisioner(StepFunctionsService stepFunctions) {
        this.stepFunctions = stepFunctions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        try {
            StepFunctionsService.validateActivityName(name);
        } catch (AwsException invalidName) {
            throw new AwsException("ValidationError", TYPE + " requires a valid activity Name", 400);
        }
        if (props != null && props.hasNonNull("EncryptionConfiguration")) {
            throw new AwsException("ValidationError",
                    TYPE + " EncryptionConfiguration is not supported", 400);
        }
        resource.getAttributes().remove(TAG_SNAPSHOT);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = Map.copyOf(resource.getAttributes());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Activity previous = ctx.isUpdate()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore)
                ? stepFunctions.describeActivity(ctx.priorPhysicalId()) : null;
        Activity activity;
        if (previous != null && previous.getName().equals(name)) {
            ObjectNode snapshot = MAPPER.createObjectNode();
            snapshot.put("arn", previous.getActivityArn());
            snapshot.set("tags", MAPPER.valueToTree(previous.getTags()));
            resource.getAttributes().put(TAG_SNAPSHOT, snapshot.toString());
            stepFunctions.replaceActivityTags(previous.getActivityArn(), tags);
            activity = previous;
        } else {
            try {
                activity = stepFunctions.createActivity(name, ctx.region(), tags);
            } catch (RuntimeException failure) {
                if (previous != null) {
                    resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
                }
                throw failure;
            }
        }
        resource.setPhysicalId(activity.getActivityArn());
        resource.getAttributes().put("Arn", activity.getActivityArn());
        resource.getAttributes().put("Name", activity.getName());
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions activity", physicalId,
                () -> stepFunctions.deleteActivity(physicalId), "ActivityDoesNotExist");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(TAG_SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        ReplacementCleanup.mergeDisplaced(previous, attempted);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        String raw = resource.getAttributes().get(TAG_SNAPSHOT);
        if (raw == null) {
            return true;
        }
        try {
            JsonNode snapshot = MAPPER.readTree(raw);
            Map<String, String> tags = new HashMap<>();
            snapshot.path("tags").properties().iterator()
                    .forEachRemaining(tag -> tags.put(tag.getKey(), tag.getValue().asString()));
            stepFunctions.replaceActivityTags(snapshot.path("arn").asString(), tags);
            resource.getAttributes().remove(TAG_SNAPSHOT);
            return true;
        } catch (JacksonException failure) {
            throw new IllegalStateException("Could not read activity update snapshot for "
                    + resource.getLogicalId(), failure);
        }
    }
}
