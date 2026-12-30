package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.ServiceSetting;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions a service setting of the account in the stack's Region. Every setting has a value before a stack names
 * it, so a create takes over the one there is, and deleting the resource resets the setting to its default.
 */
@ApplicationScoped
public class SsmServiceSettingCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::SSM::ServiceSetting";
    private static final String CUSTOMIZED = "Customized";

    private final SsmService ssm;
    private final CfnResourceAccess access;

    @Inject
    public SsmServiceSettingCfnProvisioner(SsmService ssm, CfnResourceAccess access) {
        this.ssm = ssm;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean writesOverExisting(String resourceType) {
        return TYPE.equals(resourceType);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        String id = text(values, "SettingId");
        Runnable write = () -> update(id, text(values, "SettingValue"), ctx.region());
        if (creates) {
            r.setPhysicalId(ssm.getServiceSetting(id, ctx.region()).getArn());
            takeOver(r, null, Map.of(), ctx, write);
        } else {
            change(r, null, Map.of(), ctx, write);
        }
        ServiceSetting setting = ssm.getServiceSetting(id, ctx.region());
        r.getAttributes().put("Arn", setting.getArn());
        r.getAttributes().put("Status", setting.getStatus());
        r.getAttributes().put("LastModifiedDate", setting.getLastModifiedDate().toString());
        r.getAttributes().put("LastModifiedUser", setting.getLastModifiedUser());
        settle(r, Map.of(), digest);
    }

    private void update(String id, String value, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("SettingId", id).put("SettingValue", value);
        access.require("ssm:UpdateServiceSetting", request, region);
        ssm.updateServiceSetting(id, value, region);
    }

    private void reset(String id, String region) {
        access.require("ssm:ResetServiceSetting", MAPPER.createObjectNode().put("SettingId", id), region);
        ssm.resetServiceSetting(id, region);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ServiceSetting setting = ssm.getServiceSetting(physicalId, region);
        return MAPPER.createObjectNode().put("Value", setting.getSettingValue())
                .put("Customized", CUSTOMIZED.equals(setting.getStatus()));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (held.equals(held(resourceType, physicalId, region))) {
            return;
        }
        if (held.path("Customized").asBoolean()) {
            update(physicalId, text(held, "Value"), region);
        } else {
            reset(physicalId, region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (CUSTOMIZED.equals(ssm.getServiceSetting(physicalId, region).getStatus())) {
            reset(physicalId, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
