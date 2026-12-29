package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rum.RumDataService;
import io.floci.aws.services.rum.RumService;
import io.floci.aws.services.rum.model.AppMonitor;
import io.floci.aws.services.rum.model.RumResourcePolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::RUM::AppMonitor}, whose physical ID is its name. A setting the template drops stays, as after
 * an UpdateAppMonitor without it. The resource policy goes, for which the handler asks for DeleteResourcePolicy.
 */
@ApplicationScoped
public class RumCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::RUM::AppMonitor";
    /** The IDs of the app monitors the resource made, by their names. */
    private static final String MADE_ATTR = "__FlociAppMonitorIds";
    private static final String POLICY = "ResourcePolicy";

    private final RumService rum;
    private final RumDataService data;

    @Inject
    public RumCfnProvisioner(RumService rum, RumDataService data) {
        this.rum = rum;
        this.data = data;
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
        String region = ctx.region();
        String name = text(values, "Name");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ObjectNode settings = take(values, "Domain", "DomainList", "CwLogEnabled", "AppMonitorConfiguration",
                "CustomEvents", "DeobfuscationConfiguration");
        if (settings.has("AppMonitorConfiguration")) {
            // A request of its own sets the destinations, PutRumMetricsDestination, which is not made here.
            settings.set("AppMonitorConfiguration", structure(settings, "AppMonitorConfiguration")
                    .without("MetricDestinations"));
        }
        if (creates) {
            ObjectNode request = settings.setAll(take(values, "Name", "Platform"));
            tags.forEach(request.putObject("Tags")::put);
            create(TYPE, name, "ConflictException", () -> rum.createAppMonitor(region, request));
            r.setPhysicalId(name);
            if (values.hasNonNull(POLICY)) {
                putPolicy(region, name, values);
            }
        } else {
            change(r, name, tags, ctx, () -> {
                if (!ctx.leavesAllBut(TYPE, props, POLICY, "Tags")) {
                    rum.updateAppMonitor(region, name, settings);
                }
                if (values.hasNonNull(POLICY)) {
                    if (!ctx.leaves(TYPE, props, POLICY)) {
                        putPolicy(region, name, values);
                    }
                } else if (ctx.changes(TYPE, props).written().contains(POLICY)) {
                    data.replaceResourcePolicy(region, name, null);
                }
            });
        }
        String id = rum.getAppMonitor(region, name).getId();
        if (creates) {
            recordMade(r, stub ? null : ctx.priorPhysicalId(), name, id);
        }
        r.getAttributes().put("Id", id);
        settle(r, tags, digest);
    }

    private void putPolicy(String region, String name, JsonNode values) {
        data.putResourcePolicy(region, name, take(values.path(POLICY), "PolicyDocument", "PolicyRevisionId"));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.valueToTree(rum.getAppMonitor(region, physicalId));
        return held.set(POLICY, MAPPER.valueToTree(data.heldResourcePolicy(region, physicalId)));
    }

    /** What an earlier Floci held says nothing of the policy, which stays then. */
    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        ObjectNode monitor = held.deepCopy().asObject();
        JsonNode policy = monitor.remove(POLICY);
        rum.replaceAppMonitor(region, MAPPER.convertValue(monitor, AppMonitor.class));
        if (policy != null) {
            data.replaceResourcePolicy(region, physicalId, MAPPER.convertValue(policy, RumResourcePolicy.class));
        }
    }

    @Override
    Map<String, String> heldTags(String name, String region) {
        Map<String, String> tags = rum.getAppMonitor(region, name).getTags();
        return tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }

    @Override
    void tag(String name, Map<String, String> tags, String region) {
        Map<String, String> all = heldTags(name, region);
        all.putAll(tags);
        retag(name, all, region);
    }

    @Override
    void untag(String name, List<String> keys, String region) {
        Map<String, String> left = heldTags(name, region);
        keys.forEach(left::remove);
        retag(name, left, region);
    }

    private void retag(String name, Map<String, String> tags, String region) {
        AppMonitor monitor = MAPPER.convertValue(rum.getAppMonitor(region, name), AppMonitor.class);
        monitor.setTags(tags);
        rum.replaceAppMonitor(region, monitor);
    }

    /** Adds the monitor just made to those the resource had, among them {@code prior}, which it has until now. */
    private static void recordMade(StackResource r, String prior, String name, String id) {
        ObjectNode made = made(r);
        String priorId = r.getAttributes().get("Id");
        if (prior != null && priorId != null && !made.has(prior)) {
            made.put(prior, priorId);
        }
        r.getAttributes().put(MADE_ATTR, made.put(name, id).toString());
    }

    private static ObjectNode made(StackResource r) {
        String recorded = r.getAttributes().get(MADE_ATTR);
        return recorded == null ? MAPPER.createObjectNode() : (ObjectNode) MAPPER.readTree(recorded);
    }

    /** Deletes the monitor with its events, its resource policy and its metrics destinations. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> data.deleteAppMonitor(region, physicalId),
                "ResourceNotFoundException");
    }

    /** Leaves an app monitor alone that somebody made under the name of the one the stack had made, which is gone. */
    @Override
    void deleteOwned(StackResource owner, String resourceType, String name, String region) {
        String id = JsonNodes.asText(made(owner).path(name), null);
        if (id == null) {
            delete(resourceType, name, region);
            return;
        }
        CfnDeletes.safeDelete(resourceType, name, () -> data.deleteAppMonitor(region, name, id),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
