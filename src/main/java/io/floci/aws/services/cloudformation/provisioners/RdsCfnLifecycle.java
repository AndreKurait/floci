package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What the RDS types with a provisioner of their own share: an update changes only the tags the stack owns, and an
 * update in place is undone from the snapshot taken before it.
 */
abstract class RdsCfnLifecycle implements CfnSnapshotUndo {

    static final String SNAPSHOT_ATTR = "__FlociRdsUpdateSnapshot";
    static final String TAG_KEYS_ATTR = "__FlociRdsTagKeys";
    static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    abstract RdsService rds();

    abstract String type();

    /** Puts what {@link #restoreSettings} needs into {@code snapshot}: the settings the resource has now. */
    abstract void recordSettings(String name, String region, ObjectNode snapshot);

    /** Puts back what {@link #recordSettings} recorded, the tags aside, and answers the resource's ARN. */
    abstract String restoreSettings(String name, String region, JsonNode snapshot);

    @Override
    public Set<String> resourceTypes() {
        return Set.of(type());
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    static void begin(StackResource r) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(r);
    }

    /** Whether a stack from before the type had a provisioner holds the dispatcher's stub, which names no resource. */
    static boolean isStub(StackResource r, ProvisionContext ctx) {
        return ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
    }

    static String required(ProvisionContext ctx, JsonNode props, String name) {
        return CfnPropertyTypes.requireText(name, ctx.resolveOptional(props, name));
    }

    /** Runs {@code create}, which answers {@code takenCode} for a name that is taken. */
    <T> T create(String name, String takenCode, Supplier<T> create) {
        try {
            return create.get();
        } catch (AwsException e) {
            if (takenCode.equals(e.getErrorCode())) {
                throw CfnExceptions.alreadyExists(type(), name);
            }
            throw e;
        }
    }

    /** Runs {@code change} and moves the stack's tags, after {@link #recordSettings}. A failure puts both back. */
    void updateInPlace(StackResource r, ProvisionContext ctx, String name, String arn, Map<String, String> current,
                       Map<String, String> tags, Runnable change) {
        updateInPlace(r, ctx, name, arn, current, tags, Set.of(), change);
    }

    /** {@code unsent} names the recorded settings that {@code change} leaves, so that its undo leaves them too. */
    void updateInPlace(StackResource r, ProvisionContext ctx, String name, String arn, Map<String, String> current,
                       Map<String, String> tags, Set<String> unsent, Runnable change) {
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region()).put("name", name);
        recordSettings(name, ctx.region(), snapshot);
        snapshot.remove(unsent);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            change.run();
            retag(arn, owned, tags, ctx.region());
        });
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = CfnRollback.snapshotText(snapshot, "region");
        String arn = restoreSettings(CfnRollback.snapshotText(snapshot, "name"), region, snapshot);
        retag(arn, Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot), region);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
    }

    private void retag(String arn, Collection<String> managed, Map<String, String> tags, String region) {
        CfnRollback.reconcileTags(managed, tags, dropped -> rds().removeTagsFromResource(arn, dropped, region),
                desired -> rds().addTagsToResource(arn, desired, region));
    }

    /** The name in {@code arn}, by which RDS looks a resource up in the caller's account. */
    static String name(String arn) {
        return AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).resourceId() : arn;
    }

    static List<String> texts(JsonNode values) {
        return values.valueStream().map(JsonNodes::asText).toList();
    }
}
