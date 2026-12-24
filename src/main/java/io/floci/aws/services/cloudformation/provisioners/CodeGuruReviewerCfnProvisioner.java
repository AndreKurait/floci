package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codegurureviewer.CodeGuruReviewerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * Provisions {@code AWS::CodeGuruReviewer::RepositoryAssociation}. Its physical ID is the ARN, and every change makes
 * another association.
 */
@ApplicationScoped
public class CodeGuruReviewerCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CodeGuruReviewer::RepositoryAssociation";

    private final CodeGuruReviewerService reviewer;

    @Inject
    public CodeGuruReviewerCfnProvisioner(CodeGuruReviewerService reviewer) {
        this.reviewer = reviewer;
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
        ObjectNode repository = InPlaceCfnLifecycle.MAPPER.createObjectNode();
        repository.set(InPlaceCfnLifecycle.text(values, "Type"),
                InPlaceCfnLifecycle.take(values, "Name", "Owner", "BucketName", "ConnectionArn"));
        InPlaceCfnLifecycle.create(TYPE, InPlaceCfnLifecycle.text(values, "Name"), "ConflictException",
                () -> r.setPhysicalId(reviewer.associateRepository(repository, null, ctx.resolveTags(props, "Tags"),
                        ctx.region()).getAssociationArn()));
        r.getAttributes().put("AssociationArn", r.getPhysicalId());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> reviewer.disassociateRepository(physicalId, region),
                "NotFoundException");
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
