package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesReputationEntityService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.SesTenantService;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.Tenant;
import io.floci.aws.services.ses.model.TenantResourceAssociation;
import io.floci.aws.services.ses.model.TenantSuppressionAttributes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** SES's tenants, with the resources a template associates with them and their reputation policy. */
@ApplicationScoped
public class SesTenantCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TENANT = "AWS::SES::Tenant";
    private static final String CHANGED_RESOURCES = "changedResources";
    private static final String ASSOCIATE = "ses:CreateTenantResourceAssociation";
    private static final String DISASSOCIATE = "ses:DeleteTenantResourceAssociation";

    private final SesService ses;
    private final SesTenantService tenants;
    private final SesReputationEntityService reputation;

    @Inject
    public SesTenantCfnProvisioner(SesService ses, SesTenantService tenants, SesReputationEntityService reputation) {
        this.ses = ses;
        this.tenants = tenants;
        this.reputation = reputation;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TENANT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        PropertyChanges changes = ctx.changes(TENANT, props);
        boolean creates = !ctx.isUpdate() || stub || changes.requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        String region = ctx.region();
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        JsonNode suppression = values.path("SuppressionAttributes");
        List<String> reasons = texts(suppression, "SuppressedReasons");
        String scope = text(suppression, "SuppressionScope");
        String policy = text(values.path("ReputationEntity").path("Policy"), "ReputationEntityPolicy");
        List<String> resources = resources(values);
        if (creates) {
            String name = text(values, "TenantName");
            create(TENANT, name, "AlreadyExistsException", () -> r.setPhysicalId(tenants.createTenant(name,
                    listed(tags), reasons, scope, ctx.accountId(), region).tenantName()));
            if (policy != null) {
                ctx.requireCall(r, "ses:UpdateReputationEntityPolicy", policy(tenant(r, region), policy));
                setPolicy(tenant(r, region), policy, region);
            }
            resources.forEach(arn -> ctx.requireCall(r, ASSOCIATE, association(name, arn)));
            resources.forEach(arn -> ses.createTenantResourceAssociation(name, arn, ctx.accountId(), region));
        } else {
            Tenant tenant = tenant(r, region);
            String name = tenant.tenantName();
            // What the update leaves is not written again: it may have been changed outside the stack since.
            // A scope that is not given is the account's, which is what a tenant without the pair has.
            boolean suppresses = changes.kindOf("SuppressionAttributes") != null
                    && !ctx.leaves(TENANT, props, "SuppressionAttributes") && (reasons == null
                    ? tenant.suppressionAttributes() != null
                    : !new TenantSuppressionAttributes(reasons, scope).equals(tenant.suppressionAttributes()));
            boolean setsPolicy = policy != null && !policy.equals(tenant.reputationPolicy())
                    && !ctx.leaves(TENANT, props, "ReputationEntity");
            boolean leavesResources = ctx.leaves(TENANT, props, "ResourceAssociations");
            // Only what this property named goes: other resources were associated outside the stack.
            List<String> before = resources(CfnPropertyTypes.readValidated(TENANT, ctx.priorProperties(),
                    ctx.priorEngine()));
            List<String> held = associated(tenant, region);
            List<String> dropped = held.stream().filter(arn -> before.contains(arn) && !resources.contains(arn))
                    .toList();
            List<String> added = leavesResources ? List.of()
                    : resources.stream().filter(arn -> !held.contains(arn)).toList();
            if (suppresses) {
                ObjectNode request = take(suppression, "SuppressedReasons", "SuppressionScope");
                ctx.requireCall(r, "ses:PutTenantSuppressionAttributes", request.put("TenantName", name));
            }
            if (setsPolicy) {
                ctx.requireUpdateCall(r, "ses:UpdateReputationEntityPolicy", policy(tenant, policy));
                ctx.undoneBy(r, "ses:UpdateReputationEntityPolicy", policy(tenant, tenant.reputationPolicy()));
            }
            dropped.forEach(arn -> {
                ctx.requireUpdateCall(r, DISASSOCIATE, association(name, arn));
                ctx.undoneBy(r, ASSOCIATE, association(name, arn));
            });
            added.forEach(arn -> {
                ctx.requireUpdateCall(r, ASSOCIATE, association(name, arn));
                ctx.undoneBy(r, DISASSOCIATE, association(name, arn));
            });
            change(r, tenant.tenantArn(), tags, ctx, () -> {
                rememberForUndo(r, CHANGED_RESOURCES, MAPPER.valueToTree(List.of(dropped, added)));
                if (suppresses) {
                    tenants.putSuppressionAttributes(name, reasons, scope, region);
                }
                if (setsPolicy) {
                    setPolicy(tenant, policy, region);
                }
                dropped.forEach(arn -> disassociate(tenant, arn, region));
                added.forEach(arn -> ses.createTenantResourceAssociation(name, arn, ctx.accountId(), region));
            });
        }
        r.getAttributes().put("Arn", tenant(r, region).tenantArn());
        settle(r, tags, digest);
    }

    private Tenant tenant(StackResource r, String region) {
        return tenants.getTenant(r.getPhysicalId(), region);
    }

    private static List<String> resources(JsonNode values) {
        return values.path("ResourceAssociations").valueStream().map(each -> text(each, "ResourceArn")).distinct()
                .toList();
    }

    private List<String> associated(Tenant tenant, String region) {
        return tenants.listTenantResources(tenant, null, region).stream()
                .map(TenantResourceAssociation::resourceArn).toList();
    }

    private void disassociate(Tenant tenant, String arn, String region) {
        String account = AwsArnUtils.parse(tenant.tenantArn()).accountId();
        tenants.disassociate(tenant, SesTenantService.parseResourceArn(arn, account, region), region);
    }

    private void setPolicy(Tenant tenant, String policy, String region) {
        reputation.updatePolicy("RESOURCE", tenant.tenantArn(), policy, region);
    }

    private static ObjectNode policy(Tenant tenant, String policy) {
        return MAPPER.createObjectNode().put("ReputationEntityType", "RESOURCE")
                .put("ReputationEntityReference", tenant.tenantArn()).put("ReputationEntityPolicy", policy);
    }

    private static ObjectNode association(String tenant, String arn) {
        return MAPPER.createObjectNode().put("TenantName", tenant).put("ResourceArn", arn);
    }

    static List<Tag> listed(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> new Tag(tag.getKey(), tag.getValue())).toList();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return Map.of("tenant", tenants.getTenant(physicalId, region));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        Tenant tenant = tenants.restoreSettings(MAPPER.convertValue(held.path("tenant"), Tenant.class), region);
        List<String> now = associated(tenant, region);
        JsonNode changed = held.path(CHANGED_RESOURCES);
        changed.path(1).valueStream().map(JsonNode::asString).filter(now::contains)
                .forEach(arn -> disassociate(tenant, arn, region));
        String account = AwsArnUtils.parse(tenant.tenantArn()).accountId();
        changed.path(0).valueStream().map(JsonNode::asString).filter(arn -> !now.contains(arn))
                .forEach(arn -> ses.createTenantResourceAssociation(physicalId, arn, account, region));
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return ses.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ses.tagResource(arn, region, listed(tags));
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ses.untagResource(arn, region, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> ses.deleteTenant(physicalId, region),
                "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
