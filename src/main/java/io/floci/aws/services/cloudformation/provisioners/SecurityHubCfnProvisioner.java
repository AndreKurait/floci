package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.securityhub.SecurityHubService;
import io.floci.aws.services.securityhub.model.SecurityHubAssociation;
import io.floci.aws.services.securityhub.model.SecurityHubState;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions Security Hub in a Region of an account, and its central configuration in an organization. What the account
 * has already fails, as the
 * <a href="https://docs.aws.amazon.com/cloudformation-cli/latest/userguide/resource-type-test-contract.html">contract
 * of a create handler</a> wants, but the configuration of the organization, which is always there: a stack takes it
 * over. What acts on other accounts of the organization needs the permission of the direct call.
 */
@ApplicationScoped
public class SecurityHubCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String HUB = "AWS::SecurityHub::Hub";
    private static final String STANDARD = "AWS::SecurityHub::Standard";
    private static final String AGGREGATOR = "AWS::SecurityHub::FindingAggregator";
    private static final String ADMIN = "AWS::SecurityHub::DelegatedAdmin";
    private static final String ORGANIZATION = "AWS::SecurityHub::OrganizationConfiguration";
    private static final String POLICY = "AWS::SecurityHub::ConfigurationPolicy";
    private static final String ASSOCIATION = "AWS::SecurityHub::PolicyAssociation";

    private static final String CONFLICT = "ResourceConflictException";
    /** The member of a policy's target that names one of each {@code TargetType}. */
    private static final Map<String, String> TARGETS = Map.of("ACCOUNT", "AccountId",
            "ORGANIZATIONAL_UNIT", "OrganizationalUnitId", "ROOT", "RootId");

    private final SecurityHubService securityHub;
    private final RegionResolver regionResolver;
    private final CfnResourceAccess access;

    @Inject
    public SecurityHubCfnProvisioner(SecurityHubService securityHub, RegionResolver regionResolver,
                                     CfnResourceAccess access) {
        this.securityHub = securityHub;
        this.regionResolver = regionResolver;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(HUB, STANDARD, AGGREGATOR, ADMIN, ORGANIZATION, POLICY, ASSOCIATION);
    }

    @Override
    public boolean writesOverExisting(String resourceType) {
        return ORGANIZATION.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case HUB -> hub(r, values, tags, creates, ctx);
            case STANDARD -> standard(r, values, creates, ctx.region());
            case AGGREGATOR -> aggregator(r, values, creates, ctx);
            case ADMIN -> admin(r, values, creates, ctx);
            case ORGANIZATION -> organization(r, values, creates, ctx);
            case POLICY -> policy(r, values, tags, creates, ctx);
            case ASSOCIATION -> association(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void hub(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                     ProvisionContext ctx) {
        String region = ctx.region();
        String arn = securityHub.hubArn(region);
        ObjectNode settings = take(values, "AutoEnableControls", "ControlFindingGenerator");
        if (creates) {
            ObjectNode request = take(values, "EnableDefaultStandards", "ControlFindingGenerator");
            request.set("Tags", MAPPER.valueToTree(tags));
            create(HUB, arn, CONFLICT, () -> securityHub.enableSecurityHub(region, request));
            r.setPhysicalId(arn);
            securityHub.updateSecurityHubConfiguration(region, settings);
            r.getAttributes().put("SubscribedAt", Instant.now().toString());
        } else {
            change(r, arn, tags, ctx, () -> securityHub.updateSecurityHubConfiguration(region, settings));
        }
        r.getAttributes().put("ARN", arn);
    }

    private void standard(StackResource r, JsonNode values, boolean creates, String region) {
        if (creates) {
            String standard = text(values, "StandardsArn");
            if (securityHub.enabledStandards(region, null).containsValue(standard)) {
                throw CfnExceptions.alreadyExists(STANDARD, standard);
            }
            ObjectNode request = MAPPER.createObjectNode();
            request.putArray("StandardsSubscriptionRequests").addObject().put("StandardsArn", standard);
            r.setPhysicalId(securityHub.enableStandards(region, request).keySet().iterator().next());
        }
        r.getAttributes().put("StandardsSubscriptionArn", r.getPhysicalId());
    }

    private void aggregator(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "RegionLinkingMode", "Regions");
        if (creates) {
            r.setPhysicalId(securityHub.createFindingAggregator(region, request).getAggregatorArn());
        } else {
            change(r, null, Map.of(), ctx, () -> updateAggregator(r.getPhysicalId(), request, region));
        }
        r.getAttributes().put("FindingAggregatorArn", r.getPhysicalId());
        r.getAttributes().put("FindingAggregationRegion", region);
    }

    private void updateAggregator(String arn, ObjectNode request, String region) {
        securityHub.updateFindingAggregator(region, request.put("FindingAggregatorArn", arn));
    }

    private void admin(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (creates) {
            String region = ctx.region();
            String account = text(values, "AdminAccountId");
            ctx.requireCall(r, "securityhub:EnableOrganizationAdminAccount", adminRequest(account));
            if (account.equals(securityHub.organizationAdminState(region).getAdminAccountId())) {
                throw CfnExceptions.alreadyExists(ADMIN, account);
            }
            securityHub.enableOrganizationAdminAccount(region, account, null);
            r.setPhysicalId(account + "/" + region);
        }
        r.getAttributes().put("DelegatedAdminIdentifier", r.getPhysicalId());
        r.getAttributes().put("Status", "ENABLED");
    }

    private static ObjectNode adminRequest(String account) {
        return MAPPER.createObjectNode().put("AdminAccountId", account);
    }

    private void organization(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "AutoEnable", "AutoEnableStandards");
        if (values.hasNonNull("ConfigurationType")) {
            request.putObject("OrganizationConfiguration").put("ConfigurationType", text(values, "ConfigurationType"));
        }
        ctx.requireCall(r, "securityhub:UpdateOrganizationConfiguration", request);
        // Refuses an account that does not administer the organization before there is something to undo.
        settledOrganization(region);
        Runnable write = () -> securityHub.updateOrganizationConfiguration(region, request);
        if (creates) {
            r.setPhysicalId(regionResolver.getAccountId() + "/" + region + "/securityhub-organization-configuration");
            takeOver(r, null, Map.of(), ctx, write);
        } else {
            change(r, null, Map.of(), ctx, write);
        }
        r.getAttributes().put("OrganizationConfigurationIdentifier", r.getPhysicalId());
        r.getAttributes().put("Status", settledOrganization(region).getOrganizationConfigurationStatus());
        r.getAttributes().put("MemberAccountLimitReached", "false");
    }

    private SecurityHubState settledOrganization(String region) {
        SecurityHubState state = securityHub.organizationConfiguration(region);
        while ("PENDING".equals(state.getOrganizationConfigurationStatus())) {
            state = securityHub.organizationConfiguration(region);
        }
        return state;
    }

    private void policy(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "Name", "Description", "ConfigurationPolicy");
        if (creates) {
            request.set("Tags", MAPPER.valueToTree(tags));
            create(POLICY, text(values, "Name"), CONFLICT, () -> r.setPhysicalId(securityHub.policyArn(region,
                    securityHub.createConfigurationPolicy(region, request))));
        } else {
            String arn = r.getPhysicalId();
            change(r, arn, tags, ctx, () -> securityHub.updateConfigurationPolicy(region, arn, request));
        }
        JsonNode policy = securityHub.getConfigurationPolicy(region, r.getPhysicalId());
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("Id", AwsArnUtils.parse(r.getPhysicalId()).resourceAfterType());
        r.getAttributes().put("CreatedAt", text(policy, "CreatedAt"));
        r.getAttributes().put("UpdatedAt", text(policy, "UpdatedAt"));
        r.getAttributes().put("ServiceEnabled", String.valueOf(flag(policy.path("ConfigurationPolicy")
                .path("SecurityHub"), "ServiceEnabled")));
    }

    private void association(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String id = text(values, "TargetType") + "/" + text(values, "TargetId");
        String policy = text(values, "ConfigurationPolicyId");
        ctx.requireCall(r, "securityhub:StartConfigurationPolicyAssociation", targeting(id, policy));
        boolean there = associated(id, region) != null;
        if (creates) {
            if (there) {
                throw CfnExceptions.alreadyExists(ASSOCIATION, id);
            }
            securityHub.associate(region, targeting(id, policy));
            r.setPhysicalId(id);
        } else if (!there) {
            throw new AwsException("NotFound", "Resource of type '" + ASSOCIATION + "' with identifier '" + id
                    + "' was not found.", 404);
        } else {
            change(r, null, Map.of(), ctx, () -> associate(id, policy, region));
        }
        SecurityHubAssociation settled = associated(id, region);
        r.getAttributes().put("AssociationIdentifier", id);
        r.getAttributes().put("AssociationStatus", settled.getStatus());
        r.getAttributes().put("AssociationStatusMessage", Objects.requireNonNullElse(settled.getStatusMessage(), ""));
        r.getAttributes().put("AssociationType", "APPLIED");
        r.getAttributes().put("UpdatedAt", settled.getUpdatedAt());
    }

    private void associate(String id, String policy, String region) {
        SecurityHubAssociation held = associated(id, region);
        if (held == null || !policy.equals(held.getPolicyId())) {
            securityHub.associate(region, targeting(id, policy));
        }
    }

    private static ObjectNode targeting(String id, String policy) {
        String[] target = id.split("/", 2);
        ObjectNode request = MAPPER.createObjectNode().put("ConfigurationPolicyIdentifier", policy);
        request.putObject("Target").put(TARGETS.get(target[0]), target[1]);
        return request;
    }

    /** The association of the target {@code id} once a change of it is through, null when it has none. */
    private SecurityHubAssociation associated(String id, String region) {
        try {
            SecurityHubAssociation association = securityHub.association(region, targeting(id, null));
            while ("PENDING".equals(association.getStatus())) {
                association = securityHub.association(region, targeting(id, null));
            }
            return association;
        } catch (AwsException refused) {
            if ("ResourceNotFoundException".equals(refused.getErrorCode())) {
                return null;
            }
            throw refused;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        SecurityHubState state = securityHub.state(region);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case HUB -> {
                    if (state.isEnabled()) {
                        securityHub.disableSecurityHub(region);
                    }
                }
                case STANDARD -> {
                    if (state.getStandardsSubscriptions().containsKey(physicalId)) {
                        ObjectNode request = MAPPER.createObjectNode();
                        request.putArray("StandardsSubscriptionArns").add(physicalId);
                        securityHub.disableStandards(region, request);
                    }
                }
                case AGGREGATOR -> securityHub.deleteFindingAggregator(region, physicalId);
                case ADMIN -> endAdmin(physicalId.split("/", 2)[0], state, region);
                case ORGANIZATION -> endOrganization(region);
                case POLICY -> securityHub.deleteConfigurationPolicy(region, physicalId);
                default -> endAssociation(physicalId, region);
            }
        }, "ResourceNotFoundException");
    }

    private void endAdmin(String account, SecurityHubState state, String region) {
        if (account.equals(state.getAdminAccountId())) {
            access.require("securityhub:DisableOrganizationAdminAccount", adminRequest(account), region);
            securityHub.disableOrganizationAdminAccount(region, account, null);
        }
    }

    /** An organization always has a configuration, so what is left of the stack's are the values AWS starts with. */
    private void endOrganization(String region) {
        ObjectNode request = MAPPER.createObjectNode().put("AutoEnable", false).put("AutoEnableStandards", "DEFAULT");
        request.putObject("OrganizationConfiguration").put("ConfigurationType", "LOCAL");
        access.require("securityhub:UpdateOrganizationConfiguration", request, region);
        securityHub.updateOrganizationConfiguration(region, request);
    }

    private void endAssociation(String id, String region) {
        SecurityHubAssociation held = associated(id, region);
        if (held != null) {
            ObjectNode request = targeting(id, held.getPolicyId());
            access.require("securityhub:StartConfigurationPolicyDisassociation", request, region);
            securityHub.disassociate(region, request);
            associated(id, region);
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        SecurityHubState state = securityHub.state(region);
        ObjectNode held = MAPPER.createObjectNode();
        return switch (resourceType) {
            case HUB -> held.put("AutoEnableControls", state.isAutoEnableControls())
                    .put("ControlFindingGenerator", state.getControlFindingGenerator());
            case AGGREGATOR -> held.put("RegionLinkingMode", state.getRegionLinkingMode())
                    .set("Regions", state.getRegions());
            case ORGANIZATION -> {
                held.put("AutoEnable", state.isAutoEnable()).put("AutoEnableStandards", state.getAutoEnableStandards())
                        .putObject("OrganizationConfiguration")
                        .put("ConfigurationType", state.getOrganizationConfigurationType());
                yield held;
            }
            case POLICY -> {
                JsonNode policy = securityHub.getConfigurationPolicy(region, physicalId);
                yield held.put("Name", text(policy, "Name")).put("Description", text(policy, "Description"))
                        .set("ConfigurationPolicy", policy.get("ConfigurationPolicy"));
            }
            default -> associated(physicalId, region);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case HUB -> securityHub.updateSecurityHubConfiguration(region, held);
            case AGGREGATOR -> updateAggregator(physicalId, take(held, "RegionLinkingMode", "Regions"), region);
            case ORGANIZATION -> {
                securityHub.updateOrganizationConfiguration(region, held);
                settledOrganization(region);
            }
            case POLICY -> securityHub.updateConfigurationPolicy(region, physicalId, held);
            default -> {
                associate(physicalId, text(held, "policyId"), region);
                associated(physicalId, region);
            }
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return securityHub.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        securityHub.tagResource(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        securityHub.untagResource(region, arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
