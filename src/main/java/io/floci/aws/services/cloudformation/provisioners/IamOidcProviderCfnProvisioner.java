package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.ContextProviderKeyDefinition;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions {@code AWS::IAM::OIDCProvider}. {@code Ref} and {@code Arn} are the provider's ARN, which IAM forms from
 * {@code Url}, so a new URL replaces the provider. Everything else updates in place: a list the template gives is the
 * provider's whole list, a property it leaves out stays as it is, and a failed update puts back what the provider had.
 */
@ApplicationScoped
public class IamOidcProviderCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::OIDCProvider";
    private static final String NOT_FOUND = "NoSuchEntity";
    private static final String SNAPSHOT_ATTR = "__FlociIamOidcProviderUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociIamOidcProviderTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CfnIam iam;
    private final SsoAdminService identityCenter;

    @Inject
    public IamOidcProviderCfnProvisioner(CfnIam iam, SsoAdminService identityCenter) {
        this.iam = iam;
        this.identityCenter = identityCenter;
    }

    /** What a stack decides of a provider besides its URL and tags; null is what the template does not give. */
    private record Settings(List<String> clientIds, List<String> thumbprints, ContextProvider context,
                            String instanceArn) {

        static Settings of(OpenIDConnectProvider provider) {
            return new Settings(List.copyOf(provider.getClientIdList()), List.copyOf(provider.getThumbprintList()),
                    provider.getContextProvider(), provider.getIdentityCenterInstanceArn());
        }

        /** These settings, with those of {@code held} for what the template does not give. */
        Settings over(Settings held) {
            return new Settings(clientIds == null ? held.clientIds : clientIds,
                    thumbprints == null ? held.thumbprints : thumbprints,
                    context == null ? held.context : context,
                    instanceArn == null ? held.instanceArn : instanceArn);
        }
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String url = ctx.resolveOptional(props, "Url");
        Settings desired = settings(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        check(url, desired, tags);
        boolean keeps = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());

        OpenIDConnectProvider current = keeps ? find(ctx.priorPhysicalId()).orElse(null) : null;
        if (current == null) {
            create(r, url, desired, tags, ctx);
        } else {
            // What the update leaves is not written again: it may have been changed outside the stack since.
            update(r, current, settings(ctx.written(TYPE, props), ctx).over(Settings.of(current)), tags, ctx);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        publish(r, ctx.accountId());
    }

    private void create(StackResource r, String url, Settings desired, Map<String, String> tags,
                        ProvisionContext ctx) {
        String arn = iam.createOidcProvider(url, desired.clientIds(), desired.thumbprints(), tags, desired.context(),
                desired.instanceArn()).getArn();
        r.setPhysicalId(arn);
        if (ctx.isUpdate() && arn.equals(ctx.priorPhysicalId())) {
            // The one the update started from was gone, so a rollback deletes this one.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
    }

    private void update(StackResource r, OpenIDConnectProvider current, Settings desired, Map<String, String> tags,
                        ProvisionContext ctx) {
        Settings held = Settings.of(current);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Set<String> managed = ctx.leavesTags(r) ? Set.of() : Ec2Tags.touched(owned, tags);
        ObjectNode snapshot = put(MAPPER.createObjectNode().put("accountId", ctx.accountId()), held);
        CfnRollback.putTagSnapshot(snapshot, managed, current.getTags());
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r, snapshot),
                () -> settle(current.getArn(), desired, MovedTags.dropped(managed, tags),
                        ctx.givenTags(r, CfnRollback.valuesOf(tags, managed))));
    }

    private void restore(StackResource r, JsonNode snapshot) {
        JsonNode context = snapshot.path("context");
        Settings held = CfnRollback.takeTagsAlone(snapshot) ? Settings.of(iam.getOidcProvider(r.getPhysicalId()))
                : new Settings(texts(snapshot, "clientIds"), texts(snapshot, "thumbprints"),
                        context.isObject() ? MAPPER.treeToValue(context, ContextProvider.class) : null,
                        CfnRollback.snapshotText(snapshot, "instanceArn"));
        settle(r.getPhysicalId(), held, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot));
        r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
        publish(r, CfnRollback.snapshotText(snapshot, "accountId"));
    }

    /** Gives the provider these settings and tags; of its other tags the ones of {@code managedTags} go. */
    private void settle(String arn, Settings desired, Collection<String> managedTags, Map<String, String> tags) {
        OpenIDConnectProvider provider = iam.getOidcProvider(arn);
        Settings held = Settings.of(provider);
        desired.clientIds().stream().filter(id -> !held.clientIds().contains(id))
                .forEach(id -> iam.addOidcClientId(arn, id));
        held.clientIds().stream().filter(id -> !desired.clientIds().contains(id))
                .forEach(id -> iam.removeOidcClientId(arn, id));
        // IAM has no request that empties the list.
        if (!desired.thumbprints().isEmpty() && !desired.thumbprints().equals(held.thumbprints())) {
            iam.updateOidcThumbprints(arn, desired.thumbprints());
        }
        // An Identity Center instance needs the context provider, so it goes first and comes last.
        if (desired.instanceArn() == null && held.instanceArn() != null) {
            iam.updateOidcIdentityCenterInstance(arn, null);
        }
        if (!MAPPER.valueToTree(desired.context()).equals(MAPPER.valueToTree(held.context()))) {
            iam.updateOidcContextProvider(arn, desired.context());
        }
        if (desired.instanceArn() != null && !desired.instanceArn().equals(held.instanceArn())) {
            iam.updateOidcIdentityCenterInstance(arn, desired.instanceArn());
        }
        CfnRollback.reconcileTags(provider.getTags(), managedTags, tags, keys -> iam.untagOidcProvider(arn, keys),
                changed -> iam.tagOidcProvider(arn, changed));
    }

    private void publish(StackResource r, String accountId) {
        OpenIDConnectProvider provider = iam.getOidcProvider(r.getPhysicalId());
        r.getAttributes().put("Arn", provider.getArn());
        r.getAttributes().remove("IdentityStoreArn");
        // Asking makes an account's default Identity Center instance.
        if (provider.getIdentityCenterInstanceArn() != null) {
            identityCenter.resolveIdentityStoreArn(accountId, provider.getIdentityCenterInstanceArn())
                    .ifPresent(store -> r.getAttributes().put("IdentityStoreArn", store));
        }
    }

    private static Settings settings(JsonNode props, ProvisionContext ctx) {
        return new Settings(
                isGiven(props, "ClientIdList", ctx) ? distinct(ctx.resolveStringList(props, "ClientIdList")) : null,
                isGiven(props, "ThumbprintList", ctx) ? ctx.resolveStringList(props, "ThumbprintList") : null,
                isGiven(props, "ContextProvider", ctx)
                        ? context(ctx.engine().resolvePropertyShape(props.get("ContextProvider")), ctx) : null,
                ctx.resolveOptionalLimit(props, "IdentityCenterInstanceArn", TYPE));
    }

    /** Holds the template's values to what IAM's request shape declares, on an update too. */
    private static void check(String url, Settings desired, Map<String, String> tags) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        CfnIam.oidcProviderForm(url, desired.clientIds(), desired.thumbprints(), tags, desired.context(),
                desired.instanceArn()).forEach(request::putSingle);
        IamRequestShapes.check("CreateOpenIDConnectProvider", request);
    }

    static boolean isGiven(JsonNode props, String property, ProvisionContext ctx) {
        return props.has(property) && !ctx.engine().omitNoValue(props.get(property)).isMissingNode();
    }

    private static List<String> distinct(List<String> values) {
        return values.stream().distinct().toList();
    }

    /** The context provider that the property of an OIDC or SAML provider gives. */
    static ContextProvider context(JsonNode written, ProvisionContext ctx) {
        List<ContextProviderKeyDefinition> definitions = new ArrayList<>();
        for (JsonNode definition : ctx.engine().resolvePropertyShape(written.path("KeyDefinitionList"))) {
            definitions.add(new ContextProviderKeyDefinition(ctx.resolveOptional(definition, "SourceKey"),
                    ctx.resolveOptional(definition, "TargetKey")));
        }
        String subjectType = ctx.resolveOptional(written, "SubjectTypeValue");
        // The schema: "An empty value is treated as absent."
        return new ContextProvider(ctx.resolveOptional(written, "SubjectSourceKey"),
                subjectType == null || subjectType.isEmpty() ? null : subjectType,
                ctx.resolveOptional(written, "SubjectTypeSourceKey"), definitions);
    }

    private static List<String> texts(JsonNode snapshot, String field) {
        List<String> values = new ArrayList<>();
        snapshot.path(field).forEach(value -> values.add(JsonNodes.asText(value)));
        return values;
    }

    private Optional<OpenIDConnectProvider> find(String arn) {
        try {
            return Optional.of(iam.getOidcProvider(arn));
        } catch (AwsException e) {
            if (NOT_FOUND.equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (find(physicalId).isPresent()) {
            CfnDeletes.safeDelete("OIDC provider", physicalId, () -> iam.deleteOidcProvider(physicalId), NOT_FOUND);
        }
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> before.has("clientIds")
                ? put(before, Settings.of(iam.getOidcProvider(resource.getPhysicalId()))) : before);
    }

    private static ObjectNode put(ObjectNode snapshot, Settings held) {
        snapshot.put("instanceArn", held.instanceArn());
        snapshot.set("clientIds", MAPPER.valueToTree(held.clientIds()));
        snapshot.set("thumbprints", MAPPER.valueToTree(held.thumbprints()));
        return snapshot.set("context", MAPPER.valueToTree(held.context()));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        if (!CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, "Arn",
                (arn, region) -> delete(TYPE, arn, region))) {
            restore(resource, snapshot);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    /** The ARN ends in the provider's URL, and a shorter one may be another provider's. */
    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return false;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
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
}
