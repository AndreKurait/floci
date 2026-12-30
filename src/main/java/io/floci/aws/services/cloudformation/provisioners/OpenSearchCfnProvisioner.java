package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.opensearch.OpenSearchRequests;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.OpenSearchService.DomainOptions;
import io.floci.aws.services.opensearch.model.ClusterConfig;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.EbsOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for {@code AWS::OpenSearchService::Domain}, through the service the OpenSearch Service API
 * itself uses. {@code Ref} is the domain's name; {@code Fn::GetAtt} gives {@code Id}, {@code Arn}, {@code DomainArn},
 * {@code DomainEndpoint} and, for a domain in a VPC, {@code DomainEndpoints}.
 *
 * <p>A create refuses a name that is taken and is through once the domain has stopped processing, which is once its node
 * answers. An update sends the domain every setting of the template, so one the template drops is left as it is, and then
 * drives the tags the stack manages to the template's. A delete is through once the domain is gone. {@code DomainName} is
 * create-only, and so is {@code EngineVersion} unless the resource's update policy turns {@code EnableVersionUpgrade} on.
 * A version is new when it is not the previous template's: a domain upgraded through the API stays as it is while the
 * template's version does.
 */
@ApplicationScoped
public class OpenSearchCfnProvisioner implements CfnResourceProvisioner {

    static final String TYPE = "AWS::OpenSearchService::Domain";
    private static final String UPDATE_CONFIG = "es:UpdateDomainConfig";
    /** What an in-place update is about to change, for {@link #rollbackUpdate} to put back. */
    static final String SNAPSHOT_ATTR = "__FlociOpenSearchDomainUpdateSnapshot";
    /** The keys of the tags the template gave the domain: an update removes no other. */
    static final String MANAGED_TAGS_ATTR = "__FlociOpenSearchDomainManagedTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The schema's read-only properties, which a user cannot set. */
    private static final List<String> READ_ONLY = List.of("Id", "Arn", "DomainArn", "DomainEndpoint", "DomainEndpointV2",
            "DomainEndpoints", "ServiceSoftwareOptions");
    private static final int NAME_MAX_LENGTH = 28;
    /** Longer than any start: a first one downloads the engine's image. */
    private static final Duration TIMEOUT = Duration.ofMinutes(60);

    private final OpenSearchService openSearchService;
    private final CfnOperationCaller operationCaller;

    @Inject
    public OpenSearchCfnProvisioner(OpenSearchService openSearchService, CfnOperationCaller operationCaller) {
        this.openSearchService = openSearchService;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(TYPE, Set.of("DomainEndpoints"));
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
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    /** An in-place update whose own undo failed keeps its snapshot, so ContinueUpdateRollback can try it again. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> snapshot(
                find(CfnRollback.snapshotText(before, "name"), AwsArnUtils.parse(
                        CfnRollback.snapshotText(before, "arn")).region()).orElseThrow(),
                before.withArray("managedTags"), Set.copyOf(texts(before.path("newTags")))));
    }

    /** The snapshot is spent only once the restore succeeded, so one that throws can be tried again. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        restore(resource, snapshot);
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        JsonNode template = new CfnPropertyTypes.HandlerReader(ctx.engine()).read(TYPE, props);
        CfnExceptions.refuseReadOnly(template, READ_ONLY);
        String explicitName = template.path("DomainName").stringValue(null);
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no domain: taking over
        // its id is a create.
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        ProvisionContext.NamedChange change = ctx.changes(TYPE, props, explicitName, r.getLogicalId(), NAME_MAX_LENGTH,
                true, UnaryOperator.identity(), stub);
        if (!ctx.isUpdate() || stub || change.replaces()) {
            create(r, ctx, change.name(), template);
            return;
        }
        String upgrade = newVersion(ctx, props, change.name(), template);
        if (upgrade == null || upgradesInPlace(ctx)) {
            updateInPlace(r, ctx, props, change.name(), template, upgrade);
        } else if (explicitName != null) {
            throw CfnExceptions.customNamedReplacement(explicitName);
        } else {
            ctx.requireCreate(r, props, true);
            create(r, ctx, ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX_LENGTH, true), template);
        }
    }

    /** The template's engine version when it is neither the previous template's nor the one the domain runs by now, else null. */
    private String newVersion(ProvisionContext ctx, JsonNode props, String name, JsonNode template) {
        PropertyChanges changes = ctx.changes(TYPE, props);
        String version = template.path("EngineVersion").stringValue(null);
        if (version == null || !changes.changed().contains("EngineVersion") && !changes.added().contains("EngineVersion")) {
            return null;
        }
        return find(name, ctx.region()).map(Domain::getEngineVersion).filter(version::equals).isPresent() ? null : version;
    }

    private static boolean upgradesInPlace(ProvisionContext ctx) {
        JsonNode policy = ctx.updatePolicy() == null ? null : ctx.engine().resolveNodeOmittingNoValue(ctx.updatePolicy());
        return policy != null && JsonNodes.asBoolean(policy.path("EnableVersionUpgrade"), false);
    }

    private void create(StackResource r, ProvisionContext ctx, String name, JsonNode template) {
        if (find(name, ctx.region()).isPresent()) {
            throw CfnExceptions.alreadyExists(TYPE, name);
        }
        Map<String, String> tags = OpenSearchRequests.tags(template.path("Tags"));
        Domain made = openSearchService.createDomain(name, template.path("EngineVersion").stringValue(null),
                OpenSearchRequests.clusterConfig(template.path("ClusterConfig")),
                OpenSearchRequests.ebsOptions(template.path("EBSOptions")), tags, accessPolicies(template),
                OpenSearchRequests.domainOptions(template), ctx.region(), operationCaller.caller(ctx.region()));
        publish(r, made);
        recordManagedTags(r, tags.keySet());
        BooleanSupplier gone = () -> openSearchService.hasGone(made, ctx.region());
        CfnRollback.guardedCreate(r, ctx, gone,
                () -> deleteAndWait(name, () -> openSearchService.deleteCreated(made, ctx.region()), gone),
                () -> publish(r, awaitReady(name, ctx.region())));
    }

    /**
     * Every setting of the template, and the {@code upgrade} its update policy allows, null for none. The settings and
     * tags as they are now are snapshotted first, so a later resource's failure puts them back, and so does a failure
     * here.
     */
    private void updateInPlace(StackResource r, ProvisionContext ctx, JsonNode props, String name, JsonNode template,
                               String upgrade) {
        Domain live = find(name, ctx.region()).orElseThrow(() -> new AwsException("NotFound",
                "Resource of type '" + TYPE + "' with identifier '" + name + "' was not found.", 404));
        Map<String, String> tags = OpenSearchRequests.tags(template.path("Tags"));
        ArrayNode managed = managedTags(r);
        ObjectNode snapshot = snapshot(live, managed, tags.keySet());
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        publish(r, live);
        // UpdateDomainConfig keeps what it is not given, and what the update does not change is not given to it.
        ObjectNode changed = template.isObject() ? (ObjectNode) template.deepCopy() : MAPPER.createObjectNode();
        List.copyOf(changed.propertyNames()).stream().filter(property -> ctx.leaves(TYPE, props, property))
                .forEach(changed::remove);
        CfnRollback.guarded(r, ctx, false, () -> { },
                () -> restore(r, CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR)), () -> {
                    // UpgradeDomain gives options with another engine version alone.
                    if (upgrade == null && !ctx.leaves(TYPE, props, "AdvancedOptions", "DeploymentStrategyOptions")) {
                        ctx.requireMove(r, UPDATE_CONFIG, UPDATE_CONFIG,
                                MAPPER.createObjectNode().put("DomainName", name));
                    }
                    if (upgrade != null) {
                        openSearchService.upgradeDomain(name, upgrade, ctx.region());
                    }
                    openSearchService.updateDomainConfig(name, null,
                            OpenSearchRequests.clusterConfig(changed.path("ClusterConfig")),
                            OpenSearchRequests.ebsOptions(changed.path("EBSOptions")), accessPolicies(changed),
                            OpenSearchRequests.domainOptions(changed), ctx.region(), false,
                            operationCaller.caller(ctx.region()));
                    if (!ctx.leaves(TYPE, props, "Tags")) {
                        reconcileTags(live.getArn(), MovedTags.dropped(texts(managed), tags), ctx.givenTags(r, tags));
                    }
                    recordManagedTags(r, tags.keySet());
                    publish(r, awaitReady(name, ctx.region()));
                });
    }

    /** The template's policy document as the API takes it, as text. */
    private static String accessPolicies(JsonNode template) {
        JsonNode policies = template.path("AccessPolicies");
        if (policies.isMissingNode() || policies.isNull()) {
            return null;
        }
        return policies.isString() ? policies.stringValue() : policies.toString();
    }

    /** The settings, and of the tags only those the update may change: the ones the stack manages or now takes over. */
    private ObjectNode snapshot(Domain live, ArrayNode managedTags, Set<String> newTags) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", live.getDomainName());
        snapshot.put("arn", live.getArn());
        snapshot.put("engineVersion", live.getEngineVersion());
        snapshot.put("accessPolicies", openSearchService.policyOf(live));
        snapshot.set("clusterConfig", MAPPER.valueToTree(live.getClusterConfig()));
        snapshot.set("ebsOptions", MAPPER.valueToTree(live.getEbsOptions()));
        snapshot.set("options", MAPPER.valueToTree(new DomainOptions(live.getVpcOptions(),
                live.getAdvancedSecurityOptions(), live.getEncryptionAtRestOptions(),
                live.getNodeToNodeEncryptionOptions(), live.getDomainEndpointOptions(), live.getAdvancedOptions(),
                live.getIpAddressType(), live.getOffPeakWindowOptions(), live.getSoftwareUpdateOptions(),
                live.getSettings())));
        Map<String, String> tags = new LinkedHashMap<>(live.getTags());
        List<String> managed = texts(managedTags);
        tags.keySet().removeIf(key -> !managed.contains(key) && !newTags.contains(key));
        snapshot.set("tags", MAPPER.valueToTree(tags));
        snapshot.set("managedTags", managedTags);
        snapshot.set("newTags", MAPPER.valueToTree(newTags));
        return snapshot;
    }

    /**
     * Puts back what the snapshot holds, and takes away what the domain did not have, as an access policy that the
     * update gave it. The engine version goes back too: Floci stores it, and the domain's node keeps the engine it
     * started with.
     */
    private void restore(StackResource r, JsonNode snapshot) {
        String arn = JsonNodes.asText(snapshot.path("arn"));
        String name = JsonNodes.asText(snapshot.path("name"));
        String region = AwsArnUtils.parse(arn).region();
        if (!CfnRollback.takeTagsAlone(snapshot)) {
            openSearchService.restoreDomainConfig(name, snapshot.path("engineVersion").stringValue(null),
                    MAPPER.convertValue(snapshot.path("clusterConfig"), ClusterConfig.class),
                    MAPPER.convertValue(snapshot.path("ebsOptions"), EbsOptions.class),
                    snapshot.path("accessPolicies").stringValue(null),
                    MAPPER.convertValue(snapshot.path("options"), DomainOptions.class), region);
        }
        reconcileTags(arn, texts(snapshot.path("newTags")), strings(snapshot.path("tags")));
        recordManagedTags(r, texts(snapshot.path("managedTags")));
        publish(r, awaitReady(name, region));
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void reconcileTags(String arn, Collection<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired,
                dropped -> openSearchService.removeTags(arn, dropped),
                tags -> openSearchService.addTags(arn, tags));
    }

    private static ArrayNode managedTags(StackResource r) {
        JsonNode recorded = CfnRollback.updateSnapshot(r, MANAGED_TAGS_ATTR);
        return recorded instanceof ArrayNode keys ? keys : MAPPER.createArrayNode();
    }

    private static void recordManagedTags(StackResource r, Iterable<String> keys) {
        ArrayNode recorded = MAPPER.createArrayNode();
        keys.forEach(recorded::add);
        r.getAttributes().put(MANAGED_TAGS_ATTR, recorded.toString());
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(item -> texts.add(JsonNodes.asText(item)));
        return texts;
    }

    private static Map<String, String> strings(JsonNode object) {
        Map<String, String> strings = new LinkedHashMap<>();
        object.properties().forEach(entry -> strings.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return strings;
    }

    private void publish(StackResource r, Domain domain) {
        r.setPhysicalId(domain.getDomainName());
        r.getAttributes().put("Id", domain.getDomainId());
        r.getAttributes().put("Arn", domain.getArn());
        r.getAttributes().put("DomainArn", domain.getArn());
        String endpoint = openSearchService.endpointHost(domain);
        if (endpoint.isEmpty()) {
            return;
        }
        r.getAttributes().put("DomainEndpoint", endpoint);
        if (domain.getVpcOptions() != null) {
            r.getAttributes().put("DomainEndpoints", MAPPER.createObjectNode().put("vpc", endpoint).toString());
        }
    }

    private Optional<Domain> find(String name, String region) {
        return openSearchService.findDomain(name, region);
    }

    /** The domain once it has stopped processing. One that is gone meanwhile did not start. */
    private Domain awaitReady(String name, String region) {
        Instant deadline = Instant.now().plus(TIMEOUT);
        while (true) {
            Domain domain = find(name, region).filter(found -> !found.isDeleted()).orElseThrow(() -> new AwsException(
                    "NotStabilized", "Resource of type '" + TYPE + "' with identifier '" + name
                            + "' did not stabilize: its container did not start.", 400));
            if (!domain.isProcessing()) {
                return domain;
            }
            pause(name, deadline);
        }
    }

    /** One wait between two looks at the domain, which fails once {@code deadline} is past. */
    private static void pause(String name, Instant deadline) {
        if (Instant.now().isAfter(deadline)) {
            throw new AwsException("NotStabilized", "Resource of type '" + TYPE + "' with identifier '" + name
                    + "' did not stabilize: it is still processing.", 400);
        }
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for OpenSearch domain " + name, e);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteAndWait(physicalId, () -> openSearchService.deleteDomain(physicalId, region),
                () -> find(physicalId, region).isEmpty());
    }

    /** Waits until the domain is gone, as one still starting is deleted once that is through. */
    private static void deleteAndWait(String name, Runnable delete, BooleanSupplier gone) {
        CfnDeletes.safeDelete("OpenSearch domain", name, () -> {
            delete.run();
            Instant deadline = Instant.now().plus(TIMEOUT);
            while (!gone.getAsBoolean()) {
                pause(name, deadline);
            }
        }, "ResourceNotFoundException");
    }
}
