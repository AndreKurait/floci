package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesReceiptRuleService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.function.UnaryOperator;

/** Provisions {@code AWS::SES::ReceiptRuleSet}, whose one property is its name. */
@ApplicationScoped
public class SesReceiptRuleSetCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::SES::ReceiptRuleSet";
    private static final int NAME_MAX = 64;

    private final SesReceiptRuleService ruleSets;

    @Inject
    public SesReceiptRuleSetCfnProvisioner(SesReceiptRuleService ruleSets) {
        this.ruleSets = ruleSets;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        ProvisionContext.NamedChange name = ctx.changes(TYPE, props, ctx.resolveOptional(props, "RuleSetName"),
                r.getLogicalId(), NAME_MAX, false, UnaryOperator.identity(), stub);
        if (ctx.isUpdate() && !stub && !name.replaces()) {
            return;
        }
        ctx.requireCreate(r, props);
        ruleSets.createReceiptRuleSet(name.name(), ctx.region());
        r.setPhysicalId(name.name());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ruleSets.deleteReceiptRuleSet(physicalId, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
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
