package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VpcEncryptionControlService;
import io.floci.aws.services.ec2.Ec2VpcEncryptionControlService.Settings;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEncryptionControl;
import io.floci.aws.services.ec2.model.VpcEncryptionExclusion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EC2::VPCEncryptionControl}, whose physical ID is the control's. A change that the resources of
 * the VPC do not allow leaves the control in a failed state, which fails the resource.
 */
@ApplicationScoped
public class Ec2VpcEncryptionControlCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::EC2::VPCEncryptionControl";
    /** What the type's exclusions are called more than those of a VPC: {@code LambdaExclusionInput}. */
    private static final String INPUT = "Input";

    private final Ec2VpcEncryptionControlService controls;
    private final Ec2Service ec2;

    @Inject
    public Ec2VpcEncryptionControlCfnProvisioner(Ec2VpcEncryptionControlService controls, Ec2Service ec2) {
        this.controls = controls;
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            create(r, values, tags, ctx);
        } else {
            // What an update leaves is not written again: it may have been changed outside the stack since. Monitor
            // mode goes with every exclusion the template names, so that one it cannot have is refused.
            JsonNode written = ctx.written(TYPE, props, values);
            Settings changed = settings(VpcEncryptionControl.MONITOR.equals(text(written, "Mode")) ? values : written,
                    INPUT);
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (changed.mode() != null || !changed.exclusions().isEmpty()) {
                    modify(ctx.region(), r.getPhysicalId(), changed);
                }
            });
        }
        describe(r, control(ctx.region(), r.getPhysicalId()));
        settle(r, tags, digest);
    }

    private void create(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        String vpcId = text(values, "VpcId");
        if (vpcId == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter VpcId", 400);
        }
        List<Tag> newTags = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(newTags);
        r.setPhysicalId(controls.create(ctx.region(), vpcId, newTags).vpcEncryptionControlId());
        // A new control monitors and excludes nothing, whatever else the template says takes a request of its own.
        Settings wanted = settings(values, INPUT);
        if (VpcEncryptionControl.ENFORCE.equals(wanted.mode())
                || wanted.exclusions().containsValue(Ec2VpcEncryptionControlService.ENABLE)) {
            ObjectNode request = take(values, "Mode").put("VpcEncryptionControlId", r.getPhysicalId());
            wanted.exclusions().forEach((exclusion, value) -> request.put(exclusion.exclusionMember(), value));
            ctx.requireCall(r, "ec2:ModifyVpcEncryptionControl", request);
            modify(ctx.region(), r.getPhysicalId(), wanted);
        }
    }

    /** The mode and the exclusions {@code values} names, each exclusion with {@code suffix} after its name. */
    static Settings settings(JsonNode values, String suffix) {
        Map<VpcEncryptionExclusion, String> exclusions = new EnumMap<>(VpcEncryptionExclusion.class);
        for (VpcEncryptionExclusion exclusion : VpcEncryptionExclusion.values()) {
            String value = text(values, exclusion.exclusionMember() + suffix);
            if (value != null) {
                exclusions.put(exclusion, value);
            }
        }
        return new Settings(text(values, "Mode"), exclusions);
    }

    private void modify(String region, String id, Settings wanted) {
        VpcEncryptionControl changed = controls.modify(region, id, wanted);
        if (changed.isFailed()) {
            throw new AwsException("NotStabilized", "The VPC encryption control " + id + " is in the state "
                    + changed.state() + ": " + changed.stateMessage(), 400);
        }
    }

    private static void describe(StackResource r, VpcEncryptionControl control) {
        r.getAttributes().put("VpcEncryptionControlId", control.vpcEncryptionControlId());
        r.getAttributes().put("State", control.state());
        r.getAttributes().put("StateMessage", control.stateMessage());
        for (VpcEncryptionExclusion exclusion : VpcEncryptionExclusion.values()) {
            String attribute = "ResourceExclusions." + exclusion.member();
            r.getAttributes().put(attribute + ".State", exclusion.stateIn(control.exclusions()));
            r.getAttributes().put(attribute + ".StateMessage", VpcEncryptionControl.SUCCEEDED);
        }
    }

    private VpcEncryptionControl control(String region, String id) {
        return controls.describe(region, List.of(id), List.of()).getFirst();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return control(region, physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        controls.restore(region, MAPPER.convertValue(held, VpcEncryptionControl.class));
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Ec2Tags.current(ec2, region, id);
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        ec2.createTags(region, List.of(id), Ec2Tags.validatedTags(tags));
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        ec2.deleteTags(region, List.of(id), keys.stream().map(key -> new Tag(key, null)).toList());
    }

    /** A control goes with its VPC, so one whose VPC was deleted first is gone already. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> controls.delete(region, physicalId),
                "InvalidVpcEncryptionControlId.NotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
