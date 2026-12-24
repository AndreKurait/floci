package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.emrcontainers.EmrContainersService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions {@code AWS::EMRContainers::JobTemplate}. Its physical ID is the ARN; every change makes another template,
 * which may have the name of the one it replaces.
 */
@ApplicationScoped
public class EmrContainersJobTemplateCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EMRContainers::JobTemplate";
    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(Map.of(),
            Set.of("Properties", "JobTags", "ParameterConfiguration"), Set.of(), true);

    private final EmrContainersService emrContainers;

    @Inject
    public EmrContainersJobTemplateCfnProvisioner(EmrContainersService emrContainers) {
        this.emrContainers = emrContainers;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        ctx.requireCreate(r, props);
        JsonNode values = InPlaceCfnLifecycle.values(r, props, ctx);
        ObjectNode request = InPlaceCfnLifecycle.MAPPER.createObjectNode().put("clientToken",
                UUID.randomUUID().toString());
        request.set("name", values.path("Name"));
        ObjectNode data = (ObjectNode) ApiShapeConverter.convert(values.path("JobTemplateData"), API_NAMES);
        data.path("parameterConfiguration").properties().forEach(parameter ->
                parameter.setValue(ApiShapeConverter.convert(parameter.getValue(), API_NAMES)));
        request.set("jobTemplateData", data);
        ctx.resolveTags(props, "Tags").forEach(request.putObject("tags")::put);
        String arn = InPlaceCfnLifecycle.text(emrContainers.createJobTemplate(request), "arn");
        r.setPhysicalId(arn);
        JsonNode made = emrContainers.describeJobTemplate(AwsArnUtils.afterLastSlash(arn)).path("jobTemplate");
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("Id", InPlaceCfnLifecycle.text(made, "id"));
        r.getAttributes().put("CreatedAt", InPlaceCfnLifecycle.text(made, "createdAt"));
        r.getAttributes().put("CreatedBy", InPlaceCfnLifecycle.text(made, "createdBy"));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String id = AwsArnUtils.afterLastSlash(physicalId);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            // DeleteJobTemplate answers a template that is gone as any other request it cannot read.
            emrContainers.describeJobTemplate(id);
            emrContainers.deleteJobTemplate(id);
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        // An update that replaced nothing left the resource as it was.
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }
}
