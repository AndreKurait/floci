package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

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
        ReplacementCleanup.endRollbackRetry(resource);
        JsonNode given = given(TYPE, props, ctx);
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no version.
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        ctx.requireCreate(resource, props);
        StateMachineVersion version = stepFunctions.publishStateMachineVersion(
                given.path("StateMachineArn").stringValue(), given.path("StateMachineRevisionId").stringValue(null),
                given.path("Description").stringValue(null));
        resource.setPhysicalId(version.getStateMachineVersionArn());
        resource.getAttributes().put("Arn", version.getStateMachineVersionArn());
    }

    /**
     * The properties of a version or an alias as its schema has them. The schema allows no empty description, no
     * {@code Arn} and no member it does not declare; what a stack has of these already is left out, so that neither
     * its next update nor its way back is refused for it.
     */
    static JsonNode given(String type, JsonNode props, ProvisionContext ctx) {
        ObjectNode declared = props instanceof ObjectNode object ? object.deepCopy()
                : JsonNodeFactory.instance.objectNode();
        // Also in an update that replaces the resource, as a new revision does a version, or that follows a failed one.
        boolean hasItAlready = ctx.takesFormerValues() || ctx.previouslyDeclared("Description")
                && !ctx.valueChanges(type, props).contains("Description");
        if (hasItAlready && "".equals(ctx.resolveOptionalWritten(props, "Description"))) {
            declared.remove("Description");
        }
        if (ctx.takesFormerValues()) {
            return CfnPropertyTypes.readFormer(type, declared, ctx.engine());
        }
        declared.remove(declared.propertyNames().stream()
                .filter(name -> ctx.previouslyDeclared(name) && !CfnPropertyTypes.takes(type, name)).toList());
        JsonNode given = CfnPropertyTypes.readValidated(type, declared, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(type).readOnly());
        return given;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions state machine version", physicalId,
                () -> stepFunctions.deleteStateMachineVersion(physicalId), "StateMachineDoesNotExist");
    }
}
