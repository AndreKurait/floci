package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::StepFunctions::StateMachineVersion} through {@code PublishStateMachineVersion}.
 * {@code Ref} and {@code Fn::GetAtt Arn} are the version ARN. Every property is create-only, so a change
 * publishes a new version and the displaced one is deleted after the stack update commits, as for any
 * replacement. Publishing is idempotent for an unchanged revision, as in Step Functions itself, so a
 * changed Description alone returns the version already published for that revision.
 */
@ApplicationScoped
public class StepFunctionsVersionCfnProvisioner implements CfnResourceProvisioner {
    private static final String TYPE = "AWS::StepFunctions::StateMachineVersion";

    private final StepFunctionsService stepFunctions;

    @Inject
    public StepFunctionsVersionCfnProvisioner(StepFunctionsService stepFunctions) {
        this.stepFunctions = stepFunctions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        String stateMachineArn = ctx.resolveOptional(props, "StateMachineArn");
        if (stateMachineArn == null || stateMachineArn.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires StateMachineArn", 400);
        }
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        ctx.requireCreate(resource, props);
        StateMachineVersion version = stepFunctions.publishStateMachineVersion(stateMachineArn,
                ctx.resolveOptionalWritten(props, "StateMachineRevisionId"),
                ctx.resolveOptionalWritten(props, "Description"));
        resource.setPhysicalId(version.getStateMachineVersionArn());
        resource.getAttributes().put("Arn", version.getStateMachineVersionArn());
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions state machine version", physicalId,
                () -> stepFunctions.deleteStateMachineVersion(physicalId), "StateMachineDoesNotExist");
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
        ReplacementCleanup.clear(resource);
    }

    /** A replacement is undone through the cleanup record; a kept version has nothing to put back. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }
}
