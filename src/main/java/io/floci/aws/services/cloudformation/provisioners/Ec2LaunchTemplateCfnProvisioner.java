package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2UserDataDecoder;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::EC2::LaunchTemplate} (issue #1971).
 *
 * <p>{@code TagSpecifications} entries of resource type {@code launch-template} tag the template
 * itself, as {@code CreateLaunchTemplate} does; an update reconciles the keys the template owns and
 * keeps a tag added outside the stack, as AWS does. {@code VersionDescription} describes the version
 * a create or an update publishes.
 */
@ApplicationScoped
public class Ec2LaunchTemplateCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(Ec2LaunchTemplateCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
            .build();

    private static final String LAUNCH_TEMPLATE_RESOURCE_TYPE = "launch-template";

    /** The tag keys the last deployment wrote, as {@link Ec2Tags#recordKeys} records them. */
    static final String TAG_KEYS_ATTR = "__FlociEc2LaunchTemplateTagKeys";

    private final Ec2Service ec2Service;

    @Inject
    public Ec2LaunchTemplateCfnProvisioner(Ec2Service ec2Service) {
        this.ec2Service = ec2Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::EC2::LaunchTemplate");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String previousId = r.getPhysicalId();
        LaunchTemplate existing = previousId == null ? null : findExisting(ctx.region(), previousId);
        String declaredName = ctx.resolveOptional(props, "LaunchTemplateName");
        String name;
        if (declaredName != null && !declaredName.isBlank()) {
            name = declaredName;
        } else if (existing != null) {
            // Keep the name generated at create time; generating a fresh one on every update is
            // what made an unnamed template multiply.
            name = existing.getLaunchTemplateName();
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 128, false);
        }
        LaunchTemplateData data = launchTemplateData(props, ctx);
        String region = ctx.region();
        String versionDescription = ctx.resolveOptional(props, "VersionDescription");
        Map<String, String> desiredTags = launchTemplateTags(props, ctx);
        // Every tag rule CreateTags applies (reserved keys, lengths, the count limit) is checked
        // before anything is created, so a bad tag fails the resource before a version exists.
        List<Tag> validatedTags = Ec2Tags.validatedTags(desiredTags);
        Ec2Service.validateNewResourceTags(validatedTags);
        // The ownership record this deployment replaces, kept in the rollback snapshot, since the
        // rollback walker keeps the attempted resource's attributes.
        String priorTagKeys = r.getAttributes().get(TAG_KEYS_ATTR);
        // UpdateStack re-provisions every resource. Creating unconditionally meant an explicit
        // LaunchTemplateName hit InvalidLaunchTemplateName.AlreadyExistsException, while an
        // omitted one minted a second randomly named template and orphaned the first. A template
        // whose name has not changed is updated in place by publishing a new version, which is how
        // AWS::EC2::LaunchTemplate behaves when only its LaunchTemplateData changes.
        LaunchTemplate lt;
        if (existing != null && name.equals(existing.getLaunchTemplateName())) {
            String priorLatest = existing.getLatestVersionNumber();
            String priorDefault = existing.getDefaultVersionNumber();
            // Only the keys the last deployment wrote are the stack's to remove.
            Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            String tagSnapshot = tagSnapshot(region, previousId, owned, desiredTags, priorTagKeys);
            lt = ec2Service.createLaunchTemplateVersion(region, previousId, null, null, data, versionDescription);
            LaunchTemplateSnapshot snapshot = new LaunchTemplateSnapshot(
                    region, lt.getLaunchTemplateId(), lt.getLatestVersionNumber(), priorLatest, priorDefault,
                    tagSnapshot);
            try {
                r.getAttributes().put(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(snapshot));
            } catch (JacksonException e) {
                LOG.warnv("Could not serialize Launch Template update snapshot for {0}: {1}",
                        r.getLogicalId(), e.getMessage());
            }
            // A tag write that fails puts back the new version and the tags the update touched.
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r),
                    () -> Ec2Tags.reconcileOwned(ec2Service, region, previousId, owned, desiredTags));
        } else {
            ctx.requireCreate(r, props);
            lt = ec2Service.createLaunchTemplate(region, name, data, validatedTags, versionDescription);
            // A changed name is a replacement: drop the template the previous execution created,
            // once the new one exists, so the old one is not left behind.
            if (existing != null) {
                try {
                    ec2Service.deleteLaunchTemplate(region, previousId, null);
                } catch (RuntimeException ignored) {
                    // already gone — nothing to clean up
                }
            }
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, desiredTags);
        r.setPhysicalId(lt.getLaunchTemplateId());
        r.getAttributes().put("LaunchTemplateId", lt.getLaunchTemplateId());
        r.getAttributes().put("LatestVersionNumber", lt.getLatestVersionNumber());
        r.getAttributes().put("DefaultVersionNumber", lt.getDefaultVersionNumber());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ec2Service.deleteLaunchTemplate(region, physicalId, null);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String rawSnapshot = resource.getAttributes().remove(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR);
        if (rawSnapshot != null) {
            try {
                LaunchTemplateSnapshot snapshot = MAPPER.readValue(rawSnapshot, LaunchTemplateSnapshot.class);
                if (snapshot.createdVersion() != null) {
                    CfnDeletes.safeDelete("Launch template version", snapshot.createdVersion(),
                            () -> ec2Service.deleteLaunchTemplateVersion(snapshot.region(),
                                    snapshot.launchTemplateId(), snapshot.createdVersion()),
                            "launchTemplateVersionDoesNotExist");
                }
                if (snapshot.tags() != null) {
                    Ec2Tags.restoreOwned(ec2Service, snapshot.region(), snapshot.launchTemplateId(), resource,
                            TAG_KEYS_ATTR, MAPPER.readTree(snapshot.tags()));
                }
                resource.getAttributes().put("LatestVersionNumber", snapshot.priorLatestVersion());
                resource.getAttributes().put("DefaultVersionNumber", snapshot.priorDefaultVersion());
                return true;
            } catch (Exception e) {
                LOG.errorv("Could not restore Launch Template update snapshot for {0}: {1}",
                        resource.getLogicalId(), e.getMessage());
                // Kept for the walker's retry; every step of the undo tolerates running twice.
                resource.getAttributes().put(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR, rawSnapshot);
                return false;
            }
        }
        return false;
    }

    /** An in-place update records no replacement, so the default would leave the snapshot behind. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR);
        return CfnResourceProvisioner.super.completeUpdate(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR);
    }

    /** {@code tags} holds the tag keys the update touched with their values; null when it changed no tag. */
    @RegisterForReflection
    public record LaunchTemplateSnapshot(
            String region,
            String launchTemplateId,
            String createdVersion,
            String priorLatestVersion,
            String priorDefaultVersion,
            String tags
    ) {}

    /**
     * Records the tag keys an update is about to touch, only when a value or the owned key set
     * changes, so an unchanged reuse leaves no tag snapshot.
     */
    private String tagSnapshot(String region, String launchTemplateId, Set<String> owned,
                               Map<String, String> desiredTags, String priorTagKeys) {
        Map<String, String> currentTags = Ec2Tags.current(ec2Service, region, launchTemplateId);
        if (!Ec2Tags.changesOwned(owned, desiredTags, currentTags)) {
            return null;
        }
        ObjectNode prior = MAPPER.createObjectNode();
        Ec2Tags.snapshotOwned(prior, owned, desiredTags, currentTags, priorTagKeys);
        return prior.toString();
    }

    /**
     * The in-place undo handed to {@link CfnRollback#guarded}: deletes the version the update
     * published and puts the touched tags back, as a failed stack update's rollback does.
     */
    private void undoInPlace(StackResource r) {
        if (r.getAttributes().containsKey(CfnRollback.LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR)
                && !rollbackUpdate(r)) {
            throw new IllegalStateException("Could not put launch template " + r.getPhysicalId() + " back");
        }
    }

    /**
     * The tags of the {@code launch-template} entries of {@code TagSpecifications}, in template
     * order. An entry for any other resource type describes the instances launched from the
     * template's data, which {@code LaunchTemplateData.TagSpecifications} declares, so it is not the
     * template's own tag and is left out, as {@code CreateLaunchTemplate} leaves it out.
     */
    private static Map<String, String> launchTemplateTags(JsonNode props, ProvisionContext ctx) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (props == null || !props.has("TagSpecifications")) {
            return tags;
        }
        JsonNode specifications = ctx.engine().resolveNode(props.get("TagSpecifications"));
        if (specifications == null || !specifications.isArray()) {
            return tags;
        }
        for (JsonNode specification : specifications) {
            if (!LAUNCH_TEMPLATE_RESOURCE_TYPE.equals(ctx.engine().resolve(specification.path("ResourceType")))
                    || !specification.has("Tags")) {
                continue;
            }
            ObjectNode entry = MAPPER.createObjectNode();
            entry.set("Tags", specification.get("Tags"));
            tags.putAll(ctx.resolveTags(entry, "Tags"));
        }
        return tags;
    }

    /** The template a previous execution created, or null when it is gone. */
    private LaunchTemplate findExisting(String region, String launchTemplateId) {
        try {
            return ec2Service.describeLaunchTemplates(region, List.of(launchTemplateId), List.of(), Map.of())
                    .stream().findFirst().orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private LaunchTemplateData.CapacityReservationSpecification capacityReservationSpecification(
            JsonNode raw, CloudFormationTemplateEngine engine) {
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(engine);
        String shape = CfnPropertyTypes.memberShape(
                CfnPropertyTypes.propertyShape("AWS::EC2::LaunchTemplate", "LaunchTemplateData"),
                "CapacityReservationSpecification");
        JsonNode block = types.read("LaunchTemplateData/CapacityReservationSpecification", raw, shape);
        types.finish();
        if (block == null || block.isEmpty()) {
            return null;
        }
        LaunchTemplateData.CapacityReservationSpecification specification =
                new LaunchTemplateData.CapacityReservationSpecification();
        specification.setCapacityReservationPreference(JsonNodes.asText(block.path("CapacityReservationPreference"), null));
        JsonNode targetNode = block.path("CapacityReservationTarget");
        if (targetNode.isObject()) {
            LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
            target.setCapacityReservationId(JsonNodes.asText(targetNode.path("CapacityReservationId"), null));
            target.setCapacityReservationResourceGroupArn(
                    JsonNodes.asText(targetNode.path("CapacityReservationResourceGroupArn"), null));
            specification.setCapacityReservationTarget(target);
        }
        return specification;
    }

    private LaunchTemplateData launchTemplateData(JsonNode props, ProvisionContext ctx) {
        JsonNode node = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props.get("LaunchTemplateData"));
        if (node == null || node.isNull() || node.isMissingNode()) {
            return new LaunchTemplateData();
        }
        // The class reads a version saved by an earlier release under these two names; AWS has no such property.
        for (String name : node.propertyNames()) {
            if (name.equalsIgnoreCase("IamInstanceProfileArn") || name.equalsIgnoreCase("InstanceTags")) {
                throw new AwsException("ValidationError", "LaunchTemplateData has no property " + name, 400);
            }
        }
        try {
            JsonNode written = ctx.engine().omitNoValue(props.get("LaunchTemplateData"));
            JsonNode metadataOptions = written != null && written.isObject()
                    && !CloudFormationTemplateEngine.callsIntrinsic(written) ? written.get("MetadataOptions") : null;
            LaunchTemplateData.MetadataOptions metadata = Ec2CfnMetadataOptions.read(
                    "LaunchTemplateData/MetadataOptions", metadataOptions,
                    Ec2CfnMetadataOptions.LAUNCH_TEMPLATE_SHAPE, ctx.engine());
            JsonNode dataNode = node.deepCopy();
            if (dataNode instanceof ObjectNode object) {
                object.remove("MetadataOptions");
                object.remove("CapacityReservationSpecification");
            }
            LaunchTemplateData data = MAPPER.treeToValue(dataNode, LaunchTemplateData.class);
            data.setMetadataOptions(metadata);
            JsonNode capacity = written != null && written.isObject()
                    && !CloudFormationTemplateEngine.callsIntrinsic(written)
                    ? written.get("CapacityReservationSpecification") : null;
            data.setCapacityReservationSpecification(capacityReservationSpecification(capacity, ctx.engine()));
            String encodedUserData = JsonNodes.asText(node.path("UserData"), null);
            data.setEncodedUserData(encodedUserData);
            data.setUserData(Ec2UserDataDecoder.decode(encodedUserData));
            return data;
        } catch (JacksonException e) {
            throw new AwsException("ValidationError", "LaunchTemplateData has invalid properties: "
                    + e.getOriginalMessage(), 400);
        }
    }
}
