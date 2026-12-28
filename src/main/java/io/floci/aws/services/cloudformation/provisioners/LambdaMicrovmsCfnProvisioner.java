package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmRequestShapes;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.RuntimeSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CloudFormation provisioning for AWS Lambda MicroVMs:
 * {@code AWS::Lambda::MicrovmImage} and {@code AWS::Lambda::NetworkConnector}.
 *
 * <p>A list in {@code Configuration.VpcEgressConfiguration} can come from one intrinsic
 * such as {@code Fn::Split} or contain individual references such as a security group's
 * {@code Fn::GetAtt}.</p>
 *
 * <p>Both types are identified by their ARN, the registry schemas' primaryIdentifier, so {@code Ref}
 * returns it. {@code Name} is the only createOnly property of either: an update that keeps it
 * reconciles the existing entity in place, and one that changes it creates a replacement and the
 * displaced entity is deleted once the update commits, through {@link ReplacementCleanup}. Removing
 * an explicit {@code Name} is such a change: the resource is replaced under a generated name. An
 * in-place connector update is snapshotted first, so a failed stack update puts it back.</p>
 */
@ApplicationScoped
public class LambdaMicrovmsCfnProvisioner implements CfnResourceProvisioner {

    private static final String IMAGE = "AWS::Lambda::MicrovmImage";
    private static final String NETWORK_CONNECTOR = "AWS::Lambda::NetworkConnector";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The shape {@link ProvisionContext#generatePhysicalName} gives a name: a stack-and-id prefix, a hex token. */
    private static final Pattern GENERATED_NAME = Pattern.compile("(?:(.*)-)?[0-9a-f]{12}");

    private final LambdaMicrovmsService microvmsService;

    @Inject
    public LambdaMicrovmsCfnProvisioner(LambdaMicrovmsService microvmsService) {
        this.microvmsService = microvmsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(IMAGE, NETWORK_CONNECTOR);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(NETWORK_CONNECTOR, Set.of("LatestVersion"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::Lambda::MicrovmImage" -> provisionImage(r, props, ctx);
            case "AWS::Lambda::NetworkConnector" -> provisionConnector(r, props, ctx);
            default -> throw new IllegalStateException(
                    "LambdaMicrovmsCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case "AWS::Lambda::MicrovmImage" -> CfnDeletes.safeDelete("MicroVM image", physicalId,
                    () -> microvmsService.deleteImage(region, physicalId), "ResourceNotFoundException");
            case "AWS::Lambda::NetworkConnector" -> CfnDeletes.safeDelete("network connector", physicalId,
                    () -> microvmsService.deleteConnector(region, physicalId), "ResourceNotFoundException");
            default -> { }
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return NETWORK_CONNECTOR.equals(resource.getResourceType())
                && (resource.getAttributes().containsKey(CfnRollback.NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR)
                        || MovedTags.recorded(resource));
    }

    @Override
    public void forgetUndo(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        forgetUndo(resource);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, CfnRollback.NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR, before ->
                settings(CfnRollback.snapshotText(before, "region"), CfnRollback.snapshotText(before, "arn")));
    }

    /**
     * A replacement is undone through the cleanup record, and an in-place connector update from the
     * snapshot taken before it; a connector with neither changed nothing. An image updated in place
     * keeps no snapshot and is still reported as not rolled back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        if (!NETWORK_CONNECTOR.equals(resource.getResourceType())) {
            return false;
        }
        MovedTags.restore(resource, this::tagCalls);
        // Spent only once the restore succeeded, so a restore that throws can be retried.
        String raw = resource.getAttributes().get(CfnRollback.NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the network connector update snapshot for "
                    + resource.getLogicalId(), e);
        }
        LambdaMicrovmsService.NetworkConnector restored = microvmsService.updateConnector(
                JsonNodes.asText(snapshot.path("region")), JsonNodes.asText(snapshot.path("arn")),
                textList(snapshot.path("subnetIds")), textList(snapshot.path("securityGroupIds")),
                JsonNodes.asText(snapshot.path("operatorRole"), null), JsonNodes.asText(snapshot.path("networkProtocol"), null),
                textList(snapshot.path("associatedComputeResourceTypes")));
        // The restore is an update too, so it makes the next version.
        putLatestVersion(resource, restored);
        resource.getAttributes().remove(CfnRollback.NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void provisionImage(StackResource r, JsonNode props, ProvisionContext ctx) {
        String priorName = r.getAttributes().get("Name");
        String name = nameOrPrior(ctx.resolveOptional(props, "Name"), priorName, r, ctx);
        // provision is also the update path. With the name stable, the second UpdateStack reaches
        // the service with an image that exists; the registry schema's update handler is
        // UpdateMicrovmImage, so reconcile through updateImage: createImage refuses a name that is
        // taken. A replacing update derives a different name and still creates.
        boolean reused = ctx.isUpdate() && name.equals(priorName);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        if (!reused) {
            ctx.requireCreate(r, props);
        }
        ObjectNode request = imageRequest(props, ctx);
        if (!reused) {
            request.put("name", name);
        }
        LambdaMicrovmRequestShapes.check(reused ? "UpdateMicrovmImage" : "CreateMicrovmImage", request);
        String baseImageArn = text(request, "baseImageArn");
        String buildRoleArn = text(request, "buildRoleArn");
        String codeArtifactUri = text(request.path("codeArtifact"), "uri");
        String description = text(request, "description");
        String baseImageVersion = text(request, "baseImageVersion");
        String kmsKeyIdentifier = text(request, "kmsKeyIdentifier");
        RuntimeSettings settings = RuntimeSettings.of(request);
        LambdaMicrovmsService.MicrovmImage image;
        if (!reused) {
            image = microvmsService.createImage(ctx.region(), ctx.accountId(), name, baseImageArn, buildRoleArn,
                    codeArtifactUri, description, baseImageVersion, settings, ctx.resolveTags(props, "Tags"),
                    kmsKeyIdentifier);
        } else {
            // UpdateMicrovmImage takes no tags. The image may have been changed outside the stack since.
            image = ctx.changesTagsAlone(r) ? microvmsService.getImage(ctx.region(), name)
                    : microvmsService.updateImage(ctx.region(), name, baseImageArn, buildRoleArn, codeArtifactUri,
                            description, baseImageVersion, settings, kmsKeyIdentifier);
            MovedTags.move(r, props, ctx, image.imageArn, this::tagCalls);
        }
        settle(r, ctx, attributesBefore, reused, image.imageArn);
        r.getAttributes().put("ImageArn", image.imageArn);
        r.getAttributes().put("Arn", image.imageArn);
        r.getAttributes().put("Name", image.name);
        r.getAttributes().put("LatestActiveImageVersion", image.latestActiveImageVersion);
        r.getAttributes().put("State", image.state);
    }

    /**
     * What {@code props} declare of an image as the API's request, without its name and tags. An update request
     * replaces every setting, so what the template leaves out goes back to the default.
     */
    private static ObjectNode imageRequest(JsonNode props, ProvisionContext ctx) {
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        ObjectNode declared = MAPPER.createObjectNode();
        for (String property : List.of("AdditionalOsCapabilities", "BaseImageArn", "BaseImageVersion", "BuildRoleArn",
                "CodeArtifact", "CpuConfigurations", "Description", "EgressNetworkConnectors", "Hooks",
                "KmsKeyIdentifier", "Logging", "Resources")) {
            JsonNode value = types.readProperty(IMAGE, props, property);
            if (value != null) {
                declared.set(property, value);
            }
        }
        JsonNode variables = types.readProperty(IMAGE, props, "EnvironmentVariables");
        types.finish();
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(declared, ApiShapeConverter.OMIT_NULL_PROPERTIES);
        if (variables != null) {
            ObjectNode environment = request.putObject("environmentVariables");
            variables.forEach(variable -> environment.put(text(variable, "Key"), text(variable, "Value")));
        }
        // The request turns logging off with an empty structure, the property with a boolean.
        if (request.get("logging") instanceof ObjectNode logging && logging.has("disabled")
                && logging.remove("disabled").booleanValue()) {
            logging.putObject("disabled");
        }
        return request;
    }

    private static String text(JsonNode node, String name) {
        return JsonNodes.asText(node.path(name), null);
    }

    private void provisionConnector(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR);
        String priorName = r.getAttributes().get("Name");
        String name = nameOrPrior(ctx.resolveOptional(props, "Name"), priorName, r, ctx);
        JsonNode vpc = props == null
                ? null
                : props.path("Configuration").path("VpcEgressConfiguration");
        String networkProtocol = null;
        if (vpc != null && vpc.has("NetworkProtocol")) {
            networkProtocol = ctx.engine().resolve(vpc.get("NetworkProtocol"));
        }
        List<String> subnetIds = vpcList(vpc, "SubnetIds", ctx);
        List<String> securityGroupIds = vpcList(vpc, "SecurityGroupIds", ctx);
        String operatorRole = ctx.resolveOptional(props, "OperatorRole");
        List<String> computeResourceTypes = vpcList(vpc, "AssociatedComputeResourceTypes", ctx);
        // The schema's update handler is UpdateNetworkConnector, so an update that keeps the name
        // reconciles the connector it already has instead of creating a second one.
        boolean reused = ctx.isUpdate() && name.equals(priorName);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        LambdaMicrovmsService.NetworkConnector connector;
        if (reused) {
            // UpdateNetworkConnector takes no tags. The connector may have been changed outside the stack since.
            if (ctx.changesTagsAlone(r)) {
                connector = microvmsService.getConnector(ctx.region(), ctx.priorPhysicalId());
            } else {
                snapshotConnector(r, ctx);
                connector = microvmsService.updateConnector(ctx.region(), ctx.priorPhysicalId(), subnetIds,
                        securityGroupIds, operatorRole, networkProtocol, computeResourceTypes);
            }
            MovedTags.move(r, props, ctx, connector.arn, this::tagCalls);
        } else {
            ctx.requireCreate(r, props);
            connector = microvmsService.createConnector(ctx.region(), ctx.accountId(), name, subnetIds,
                    securityGroupIds, operatorRole, UUID.randomUUID().toString(), computeResourceTypes,
                    networkProtocol);
            Map<String, String> tags = ctx.resolveTags(props, "Tags");
            if (!tags.isEmpty()) {
                microvmsService.tagResource(ctx.region(), connector.arn, tags);
            }
        }
        settle(r, ctx, attributesBefore, reused, connector.arn);
        r.getAttributes().put("Arn", connector.arn);
        r.getAttributes().put("Id", connector.id);
        r.getAttributes().put("Name", connector.name);
        putLatestVersion(r, connector);
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> microvmsService.listTags(region, arn),
                keys -> microvmsService.untagResource(region, arn, keys),
                tags -> microvmsService.tagResource(region, arn, tags));
    }

    private static void putLatestVersion(StackResource r, LambdaMicrovmsService.NetworkConnector connector) {
        r.getAttributes().put("LatestVersion", Long.toString(connector.latestVersion));
        r.getAttributes().put("LatestVersionArn",
                LambdaArnUtils.networkConnectorVersionArn(connector.arn, connector.latestVersion));
    }

    /** Records the connector's settings before an in-place update, for {@link #rollbackUpdate}. */
    private void snapshotConnector(StackResource r, ProvisionContext ctx) {
        r.getAttributes().put(CfnRollback.NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR,
                settings(ctx.region(), ctx.priorPhysicalId()).toString());
    }

    private ObjectNode settings(String region, String arn) {
        LambdaMicrovmsService.NetworkConnector current = microvmsService.getConnector(region, arn);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("arn", current.arn);
        current.subnetIds.forEach(snapshot.putArray("subnetIds")::add);
        current.securityGroupIds.forEach(snapshot.putArray("securityGroupIds")::add);
        snapshot.put("operatorRole", current.operatorRole);
        snapshot.put("networkProtocol", current.networkProtocol);
        current.associatedComputeResourceTypes.forEach(snapshot.putArray("associatedComputeResourceTypes")::add);
        return snapshot;
    }

    private static List<String> textList(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.forEach(item -> out.add(JsonNodes.asText(item)));
        return out;
    }

    /**
     * The template's name when it gives one, otherwise the generated name this resource already had,
     * and only failing both a fresh generated one. The physical id is the ARN, so the prior name comes
     * from the {@code Name} attribute recorded at create time. A prior name that was declared, not
     * generated, is not kept when the template drops it: {@code Name} is createOnly, so removing it
     * replaces the resource, as CloudFormation does.
     */
    private static String nameOrPrior(String declared, String prior, StackResource r, ProvisionContext ctx) {
        if (declared != null && !declared.isBlank()) {
            return declared;
        }
        if (ctx.isUpdate() && prior != null && wasGenerated(prior, ctx.stackName(), r.getLogicalId())) {
            return prior;
        }
        return ctx.generatePhysicalName(r.getLogicalId(), 64, false);
    }

    /** Whether {@code name} has the shape this resource's generated names have, truncation included. */
    static boolean wasGenerated(String name, String stackName, String logicalId) {
        Matcher matcher = GENERATED_NAME.matcher(name);
        if (!matcher.matches()) {
            return false;
        }
        String prefix = matcher.group(1);
        return prefix == null || (stackName + "-" + logicalId).startsWith(prefix)
                || ProvisionContext.isGeneratedPhysicalName(name, stackName, logicalId, 64, false);
    }

    /**
     * Sets the ARN as the physical id and records any replacement. A reuse records before the id
     * changes: a stack created when the physical id was still the image name or connector id names
     * the entity it reuses by that, and recording after the switch would mark it displaced and
     * delete it once the update commits.
     */
    private static void settle(StackResource r, ProvisionContext ctx, Map<String, String> attributesBefore,
                               boolean reused, String arn) {
        if (reused) {
            ReplacementCleanup.record(r, ctx, attributesBefore);
            r.setPhysicalId(arn);
            return;
        }
        r.setPhysicalId(arn);
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private static List<String> vpcList(JsonNode vpc, String property, ProvisionContext ctx) {
        return vpc != null && vpc.has(property)
                ? CfnPropertyTypes.readStringList(property, vpc.get(property), ctx.engine())
                : null;
    }
}
