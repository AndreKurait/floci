package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.appsync.model.DomainName;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Provisions AppSync's custom domain names and the API each one serves. The physical id of both is the domain name,
 * which has at most one API.
 *
 * <p>A changed {@code CertificateArn} replaces a domain name under the name it has, so AppSync refuses it as one that
 * exists, as for every type whose replacement keeps a name that must be unique.
 */
@ApplicationScoped
public class AppSyncDomainCfnProvisioner implements CfnResourceProvisioner {

    private static final String DOMAIN_NAME_TYPE = "AWS::AppSync::DomainName";
    private static final String ASSOCIATION_TYPE = "AWS::AppSync::DomainNameApiAssociation";
    private static final String NOT_FOUND = "NotFoundException";
    private static final String SNAPSHOT_ATTR = "__FlociAppSyncDomainUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociAppSyncDomainTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AppSyncService appSync;

    @Inject
    public AppSyncDomainCfnProvisioner(AppSyncService appSync) {
        this.appSync = appSync;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DOMAIN_NAME_TYPE, ASSOCIATION_TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(r);
        String domainName = required(r, props, "DomainName", ctx);
        switch (r.getResourceType()) {
            case DOMAIN_NAME_TYPE -> provisionDomainName(r, props, domainName, ctx);
            case ASSOCIATION_TYPE -> provisionAssociation(r, props, domainName, ctx);
            default -> throw new IllegalStateException(
                    "AppSyncDomainCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    private void provisionDomainName(StackResource r, JsonNode props, String domainName, ProvisionContext ctx) {
        String certificateArn = required(r, props, "CertificateArn", ctx);
        String description = ctx.resolveOptional(props, "Description");
        Map<String, String> tags = ReservedTags.stripReservedTags(ctx.resolveTags(props, "Tags"));
        boolean replaces = ctx.changes(DOMAIN_NAME_TYPE, props).requiresReplacement();
        DomainName prior = keeps(r, ctx, replaces) ? found(() -> appSync.getDomainName(domainName)).orElse(null) : null;
        if (prior == null) {
            Map<String, Object> request = new HashMap<>(Map.of("domainName", domainName,
                    "certificateArn", certificateArn, "tags", tags));
            request.put("description", description);
            ctx.requireCreate(r, props);
            appSync.createDomainName(request);
            created(r, domainName, ctx);
        } else {
            updateDomainName(r, prior, description, tags, ctx);
        }
        DomainName domain = appSync.getDomainName(domainName);
        r.getAttributes().put("DomainName", domainName);
        r.getAttributes().put("DomainNameArn", domain.getDomainNameArn());
        r.getAttributes().put("AppSyncDomainName", domain.getAppsyncDomainName());
        r.getAttributes().put("HostedZoneId", domain.getHostedZoneId());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void updateDomainName(StackResource r, DomainName domain, String description, Map<String, String> tags,
                                  ProvisionContext ctx) {
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("description", domain.getDescription());
        Ec2Tags.snapshotOwned(snapshot, owned, tags, currentTags(domain), r.getAttributes().get(TAG_KEYS_ATTR));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        String kept = ctx.changesTagsAlone(r) ? domain.getDescription() : description;
        update(r, snapshot, ctx, () -> settle(domain.getDomainName(), kept,
                ctx.leavesTags(r) ? Set.of() : MovedTags.dropped(owned, tags),
                ctx.leavesTags(r) ? Map.of() : ctx.givenTags(r, tags)));
    }

    private void provisionAssociation(StackResource r, JsonNode props, String domainName, ProvisionContext ctx) {
        String apiId = required(r, props, "ApiId", ctx);
        boolean replaces = ctx.changes(ASSOCIATION_TYPE, props).requiresReplacement();
        String priorApiId = keeps(r, ctx, replaces)
                ? found(() -> appSync.getApiAssociation(domainName).getApiId()).orElse(null) : null;
        if (priorApiId == null) {
            ctx.requireCreate(r, props);
            appSync.associateApi(domainName, apiId);
            created(r, domainName, ctx);
        } else {
            update(r, MAPPER.createObjectNode().put("apiId", priorApiId), ctx,
                    () -> appSync.replaceApiAssociation(domainName, apiId));
        }
        r.getAttributes().put("ApiAssociationIdentifier", domainName);
    }

    /** Whether the update keeps what the resource names. A stub from before this provisioner names nothing. */
    private static boolean keeps(StackResource r, ProvisionContext ctx, boolean replaces) {
        return ctx.isUpdate() && !replaces && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
    }

    private static void created(StackResource r, String domainName, ProvisionContext ctx) {
        r.setPhysicalId(domainName);
        if (ctx.isUpdate() && domainName.equals(ctx.priorPhysicalId())) {
            // The one the update started from was gone, so a rollback deletes this one.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
    }

    private void update(StackResource r, ObjectNode snapshot, ProvisionContext ctx, Runnable change) {
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r, snapshot), change);
    }

    private void restore(StackResource r, JsonNode snapshot) {
        String domainName = r.getPhysicalId();
        if (ASSOCIATION_TYPE.equals(r.getResourceType())) {
            appSync.replaceApiAssociation(domainName, CfnRollback.snapshotText(snapshot, "apiId"));
            return;
        }
        List<String> touched = snapshot.path("touched").valueStream().map(JsonNodes::asText).toList();
        String description = CfnRollback.takeTagsAlone(snapshot) ? appSync.getDomainName(domainName).getDescription()
                : CfnRollback.snapshotText(snapshot, "description");
        settle(domainName, description, touched, CfnRollback.snapshotTags(snapshot));
        Ec2Tags.restoreRecord(r, TAG_KEYS_ATTR, snapshot);
    }

    /** Gives the domain name this description and these tags; of its other tags, the {@code managed} ones go. */
    private void settle(String domainName, String description, Collection<String> managed, Map<String, String> tags) {
        DomainName domain = appSync.getDomainName(domainName);
        if (!Objects.equals(description, domain.getDescription())) {
            Map<String, Object> request = new HashMap<>();
            request.put("description", description);
            appSync.updateDomainName(domainName, request);
        }
        String arn = domain.getDomainNameArn();
        Map<String, String> current = currentTags(domain);
        Map<String, String> changed = new HashMap<>(tags);
        changed.entrySet().removeIf(tag -> Objects.equals(tag.getValue(), current.get(tag.getKey())));
        List<String> dropped = managed.stream()
                .filter(key -> !tags.containsKey(key) && current.containsKey(key)).toList();
        CfnRollback.reconcileTags(dropped, changed, keys -> appSync.untagResource(arn, keys),
                added -> appSync.tagResource(arn, added));
    }

    private static Map<String, String> currentTags(DomainName domain) {
        return domain.getTags() == null ? Map.of() : domain.getTags();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (ASSOCIATION_TYPE.equals(resourceType)) {
            CfnDeletes.safeDelete("AppSync API association", physicalId,
                    () -> appSync.disassociateApi(physicalId), NOT_FOUND);
        } else {
            CfnDeletes.safeDelete("AppSync domain name", physicalId,
                    () -> appSync.deleteDomainName(physicalId), NOT_FOUND);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            resource.getAttributes().remove(SNAPSHOT_ATTR);
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        if (!CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                (id, region) -> delete(resource.getResourceType(), id, region))) {
            restore(resource, snapshot);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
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

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    private static String required(StackResource r, JsonNode props, String property, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, property);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", r.getResourceType() + " requires " + property + ".", 400);
        }
        return value;
    }

    private static <T> Optional<T> found(Supplier<T> read) {
        try {
            return Optional.ofNullable(read.get());
        } catch (AwsException e) {
            if (NOT_FOUND.equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }
}
