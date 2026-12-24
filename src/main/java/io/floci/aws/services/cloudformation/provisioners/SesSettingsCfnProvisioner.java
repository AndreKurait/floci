package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesAccountService;
import io.floci.aws.services.ses.SesCvetService;
import io.floci.aws.services.ses.SesDedicatedIpService;
import io.floci.aws.services.ses.SesReceiptRuleService;
import io.floci.aws.services.ses.SesResourceType;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.AccountVdmAttributes;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
import io.floci.aws.services.ses.model.ReceiptFilter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SES's dedicated IP pools, custom verification email templates and receipt IP filters, by their name, and the
 * account's Virtual Deliverability Manager in a Region.
 */
@ApplicationScoped
public class SesSettingsCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String POOL = "AWS::SES::DedicatedIpPool";
    private static final String TEMPLATE = "AWS::SES::CustomVerificationEmailTemplate";
    private static final String FILTER = "AWS::SES::ReceiptFilter";
    private static final String VDM = "AWS::SES::VdmAttributes";
    private static final int NAME_MAX = 64;

    private final SesService ses;
    private final SesDedicatedIpService pools;
    private final SesCvetService templates;
    private final SesReceiptRuleService receipts;
    private final SesAccountService accounts;

    @Inject
    public SesSettingsCfnProvisioner(SesService ses, SesDedicatedIpService pools, SesCvetService templates,
                                     SesReceiptRuleService receipts, SesAccountService accounts) {
        this.ses = ses;
        this.pools = pools;
        this.templates = templates;
        this.receipts = receipts;
        this.accounts = accounts;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(POOL, TEMPLATE, FILTER, VDM);
    }

    /** An account has one Virtual Deliverability Manager in a Region. */
    @Override
    public boolean writesOverExisting(String resourceType) {
        return VDM.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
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
            case POOL -> pool(r, values, tags, creates, ctx);
            case TEMPLATE -> template(r, values, tags, creates, ctx);
            case FILTER -> filter(r, values.path("Filter"), creates, ctx);
            case VDM -> deliverabilityManager(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void pool(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        String region = ctx.region();
        String mode = text(values, "ScalingMode");
        if (creates) {
            String name = name(r, text(values, "PoolName"), true, ctx);
            create(POOL, name, "AlreadyExistsException",
                    () -> pools.createDedicatedIpPool(name, mode, SesTenantCfnProvisioner.listed(tags), region));
            r.setPhysicalId(name);
        } else {
            String name = r.getPhysicalId();
            change(r, arn(SesResourceType.DEDICATED_IP_POOL, name, ctx), tags, ctx, () -> {
                if (mode != null) {
                    pools.putDedicatedIpPoolScalingAttributes(name, mode, region);
                }
            });
        }
    }

    private void template(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        CustomVerificationEmailTemplate template = MAPPER.convertValue(take(values, "TemplateName",
                "FromEmailAddress", "TemplateSubject", "TemplateContent", "SuccessRedirectionURL",
                "FailureRedirectionURL"), CustomVerificationEmailTemplate.class);
        String name = template.getTemplateName();
        if (creates) {
            template.setTags(SesTenantCfnProvisioner.listed(tags));
            create(TEMPLATE, name, "CustomVerificationEmailTemplateAlreadyExists",
                    () -> ses.createCustomVerificationEmailTemplate(template, ctx.region()));
            r.setPhysicalId(name);
        } else {
            change(r, arn(SesResourceType.CUSTOM_VERIFICATION_EMAIL_TEMPLATE, name, ctx), tags, ctx,
                    () -> ses.replaceCustomVerificationEmailTemplate(template, ctx.region()));
        }
    }

    private void filter(StackResource r, JsonNode filter, boolean creates, ProvisionContext ctx) {
        if (creates) {
            String name = name(r, text(filter, "Name"), false, ctx);
            JsonNode addresses = filter.path("IpFilter");
            create(FILTER, name, "AlreadyExists", () -> receipts.createReceiptFilter(
                    new ReceiptFilter(name, text(addresses, "Policy"), text(addresses, "Cidr")), ctx.region()));
            r.setPhysicalId(name);
        }
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    private void deliverabilityManager(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        AccountVdmAttributes wanted = new AccountVdmAttributes(true,
                enabled(values.path("DashboardAttributes"), "EngagementMetrics"),
                enabled(values.path("GuardianAttributes"), "OptimizedSharedDelivery"));
        Runnable write = () -> accounts.putAccountVdmAttributes(ctx.region(), wanted);
        if (creates) {
            r.setPhysicalId(name(r, null, false, ctx));
            takeOver(r, null, Map.of(), ctx, write);
        } else {
            change(r, null, Map.of(), ctx, write);
        }
        r.getAttributes().put("VdmAttributesResourceId", r.getPhysicalId());
    }

    private static boolean enabled(JsonNode attributes, String name) {
        return "ENABLED".equals(text(attributes, name));
    }

    private static String name(StackResource r, String declared, boolean lowerCase, ProvisionContext ctx) {
        return declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, lowerCase);
    }

    private static String arn(SesResourceType type, String name, ProvisionContext ctx) {
        return AwsArnUtils.Arn.of("ses", ctx.region(), ctx.accountId(), type.resource(name)).toString();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case POOL -> pools.getDedicatedIpPool(physicalId, region);
            case TEMPLATE -> templates.getCustomVerificationEmailTemplate(physicalId, region);
            case VDM -> accounts.findAccountVdmAttributes(region).orElse(null);
            default -> null;
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case POOL -> pools.restoreScalingMode(physicalId, text(held, "ScalingMode"), region);
            case TEMPLATE -> templates.replaceCustomVerificationEmailTemplate(
                    MAPPER.convertValue(held, CustomVerificationEmailTemplate.class), region);
            case VDM -> accounts.restoreAccountVdmAttributes(region,
                    held.isObject() ? MAPPER.convertValue(held, AccountVdmAttributes.class) : null);
            default -> { }
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return ses.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ses.tagResource(arn, region, SesTenantCfnProvisioner.listed(tags));
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ses.untagResource(arn, region, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case POOL -> pools.deleteDedicatedIpPool(physicalId, region);
                case TEMPLATE -> templates.deleteCustomVerificationEmailTemplate(physicalId, region);
                case FILTER -> receipts.deleteReceiptFilter(physicalId, region);
                default -> accounts.putAccountVdmAttributes(region, new AccountVdmAttributes(false, false, false));
            }
        }, "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
