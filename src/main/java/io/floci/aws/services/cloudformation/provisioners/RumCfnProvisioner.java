package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rum.RumService;
import io.floci.aws.services.rum.model.AppMonitor;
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
 * an UpdateAppMonitor without it.
 */
@ApplicationScoped
public class RumCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::RUM::AppMonitor";

    private final RumService rum;

    @Inject
    public RumCfnProvisioner(RumService rum) {
        this.rum = rum;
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
            // A request of its own sets the destinations, PutRumMetricsDestination, which Floci does not have.
            settings.set("AppMonitorConfiguration", structure(settings, "AppMonitorConfiguration")
                    .without("MetricDestinations"));
        }
        if (creates) {
            ObjectNode request = settings.setAll(take(values, "Name", "Platform"));
            tags.forEach(request.putObject("Tags")::put);
            create(TYPE, name, "ConflictException", () -> rum.createAppMonitor(region, request));
            r.setPhysicalId(name);
        } else {
            change(r, name, tags, ctx, () -> rum.updateAppMonitor(region, name, settings));
        }
        r.getAttributes().put("Id", rum.getAppMonitor(region, name).getId());
        settle(r, tags, digest);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return rum.getAppMonitor(region, physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        rum.replaceAppMonitor(region, MAPPER.convertValue(held, AppMonitor.class));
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

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> rum.deleteAppMonitor(region, physicalId),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
