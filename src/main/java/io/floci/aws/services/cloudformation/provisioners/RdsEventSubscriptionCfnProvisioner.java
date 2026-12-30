package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.EventSubscription;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::RDS::EventSubscription} through the RDS service. {@code Ref} is the subscription's name, and
 * another name or topic makes a new subscription. ModifyEventSubscription has no way to unset a source type or the
 * event categories, so those stay when the template drops them, while a dropped {@code Enabled} is the default again.
 */
@ApplicationScoped
public class RdsEventSubscriptionCfnProvisioner extends RdsCfnLifecycle implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::RDS::EventSubscription";
    /** CreateEventSubscription takes a name of less than 255 characters. */
    private static final int NAME_MAX_LENGTH = 254;

    private final RdsService rds;

    @Inject
    public RdsEventSubscriptionCfnProvisioner(RdsService rds) {
        this.rds = rds;
    }

    @Override
    RdsService rds() {
        return rds;
    }

    @Override
    String type() {
        return TYPE;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String topic = required(ctx, props, "SnsTopicArn");
        String sourceType = ctx.resolveOptional(props, "SourceType");
        List<String> sourceIds = ctx.resolveStringList(props, "SourceIds");
        List<String> categories = ctx.resolveStringList(props, "EventCategories");
        boolean enabled = !Boolean.FALSE.equals(ctx.resolveOptionalBoolean(props, "Enabled"));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean stub = isStub(r, ctx);
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "SubscriptionName"),
                r.getLogicalId(), NAME_MAX_LENGTH, false, UnaryOperator.identity(), stub);
        String name = change.name();
        String region = ctx.region();
        // Categories the stack had before they were checked stay as they are: its next update names them again, and
        // going back to them does too.
        boolean former = ctx.takesFormerValues() || ctx.isUpdate() && Collections.disjoint(
                ctx.changes(TYPE, props).written(), List.of("SourceType", "EventCategories"));
        List<String> checked = former ? List.of() : categories;
        if (ctx.isUpdate() && !change.replaces()) {
            EventSubscription before = subscription(region, name);
            JsonNode prior = ctx.priorProperties();
            List<String> priorIds = prior == null || !prior.has("SourceIds") ? List.of()
                    : ctx.priorEngine().resolveStringList(prior.get("SourceIds"));
            updateInPlace(r, ctx, name, before.getEventSubscriptionArn(), new HashMap<>(before.getTags()), tags,
                    () -> {
                        if (!ctx.leavesAllBut(TYPE, props, "SourceIds", "Tags")) {
                            rds.modifyEventSubscription(region, name, topic, sourceType, checked, enabled);
                            putFormerCategories(region, name, former, categories);
                        }
                        if (!ctx.leaves(TYPE, props, "SourceIds")) {
                            moveSourceIds(region, name, priorIds, sourceIds);
                        }
                    });
        } else {
            create(r, ctx, stub, () -> {
                rds.createEventSubscription(region, name, topic, sourceType, sourceIds, checked, enabled, tags);
                putFormerCategories(region, name, former, categories);
            });
            r.setPhysicalId(name);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private void putFormerCategories(String region, String name, boolean former, List<String> categories) {
        if (former && !categories.isEmpty()) {
            EventSubscription held = subscription(region, name);
            rds.replaceEventSubscriptionSettings(region, name, held.getSourceType(), held.getSourceIdsList(),
                    categories, held.isEnabled());
        }
    }

    /** Adds the ids the template gained and removes the ones it dropped; one added outside the stack stays. */
    private void moveSourceIds(String region, String name, List<String> before, List<String> after) {
        after.stream().filter(id -> !before.contains(id))
                .forEach(id -> rds.addSourceIdentifierToSubscription(region, name, id));
        for (String id : before) {
            if (!after.contains(id)) {
                try {
                    rds.removeSourceIdentifierFromSubscription(region, name, id);
                } catch (AwsException e) {
                    if (!"SourceNotFound".equals(e.getErrorCode())) {
                        throw e;
                    }
                }
            }
        }
    }

    private EventSubscription subscription(String region, String name) {
        return rds.describeEventSubscriptions(region, name, null, null).subscriptions().getFirst();
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        EventSubscription held = subscription(region, name);
        snapshot.put("sourceType", held.getSourceType()).put("enabled", held.isEnabled());
        snapshot.set("sourceIds", MAPPER.valueToTree(held.getSourceIdsList()));
        snapshot.set("categories", MAPPER.valueToTree(held.getEventCategoriesList()));
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        return rds.replaceEventSubscriptionSettings(region, name, CfnRollback.snapshotText(snapshot, "sourceType"),
                texts(snapshot.path("sourceIds")), texts(snapshot.path("categories")),
                snapshot.path("enabled").booleanValue()).getEventSubscriptionArn();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("event subscription", physicalId,
                () -> rds.deleteEventSubscription(region, physicalId), "SubscriptionNotFound");
    }
}
