package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iot.IotPackageService;
import io.floci.aws.services.iot.model.IotPackage;
import io.floci.aws.services.iot.model.IotPackageVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** AWS IoT software packages, whose physical ID is their name, and their versions, whose is both names. */
@ApplicationScoped
public class IotPackageCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String PACKAGE = "AWS::IoT::SoftwarePackage";
    private static final String VERSION = "AWS::IoT::SoftwarePackageVersion";
    private static final String TAKEN = "ConflictException";
    private static final String SEPARATOR = "|";
    private static final int PACKAGE_NAME_MAX = 128;
    private static final int VERSION_NAME_MAX = 64;
    /** The keys of a version's attributes are the template's own. */
    private static final ApiShapeConverter.Rules API_NAMES =
            new ApiShapeConverter.Rules(Map.of(), Set.of("Attributes"), Set.of(), true);

    private final IotPackageService packages;

    @Inject
    public IotPackageCfnProvisioner(IotPackageService packages) {
        this.packages = packages;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PACKAGE, VERSION);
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
            case PACKAGE -> softwarePackage(r, values, tags, creates, ctx);
            case VERSION -> packageVersion(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void softwarePackage(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                                 ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "Description");
        rename(request, "Description", "description");
        if (creates) {
            String name = name(r, text(values, "PackageName"), PACKAGE_NAME_MAX, ctx);
            request.set("tags", MAPPER.valueToTree(tags));
            create(PACKAGE, name, TAKEN, () -> packages.createPackage(name, request, region));
            r.setPhysicalId(name);
        } else {
            change(r, packages.getPackage(r.getPhysicalId(), region).packageArn(), tags, ctx,
                    () -> packages.updatePackage(r.getPhysicalId(), request, region));
        }
        r.getAttributes().put("PackageArn", packages.getPackage(r.getPhysicalId(), region).packageArn());
    }

    private void packageVersion(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                                ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(
                take(values, "Description", "Attributes", "Artifact", "Recipe"), API_NAMES);
        if (creates) {
            String packageName = text(values, "PackageName");
            String name = name(r, text(values, "VersionName"), VERSION_NAME_MAX, ctx);
            String id = packageName + SEPARATOR + name;
            request.set("tags", MAPPER.valueToTree(tags));
            create(VERSION, id, TAKEN, () -> packages.createPackageVersion(packageName, name, request, region));
            r.setPhysicalId(id);
        } else {
            change(r, version(r.getPhysicalId(), region).packageVersionArn(), tags, ctx,
                    () -> packages.updatePackageVersion(packageOf(r.getPhysicalId()), versionOf(r.getPhysicalId()),
                            request, region));
        }
        IotPackageVersion made = version(r.getPhysicalId(), region);
        r.getAttributes().put("PackageVersionArn", made.packageVersionArn());
        r.getAttributes().put("Status", made.status());
    }

    private static String name(StackResource r, String named, int max, ProvisionContext ctx) {
        return named != null ? named : ctx.generatePhysicalName(r.getLogicalId(), max, false);
    }

    private static String packageOf(String physicalId) {
        return physicalId.substring(0, physicalId.indexOf(SEPARATOR));
    }

    private static String versionOf(String physicalId) {
        return physicalId.substring(physicalId.indexOf(SEPARATOR) + 1);
    }

    private IotPackageVersion version(String physicalId, String region) {
        return packages.getPackageVersion(packageOf(physicalId), versionOf(physicalId), region);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return PACKAGE.equals(resourceType) ? packages.getPackage(physicalId, region) : version(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (PACKAGE.equals(resourceType)) {
            packages.restorePackage(MAPPER.convertValue(held, IotPackage.class), region);
        } else {
            packages.restorePackageVersion(MAPPER.convertValue(held, IotPackageVersion.class), region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return packages.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        packages.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        packages.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (PACKAGE.equals(resourceType)) {
                packages.deletePackage(physicalId, region);
            } else {
                packages.deletePackageVersion(packageOf(physicalId), versionOf(physicalId), region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
