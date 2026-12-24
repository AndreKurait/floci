package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.appintegrations.AppIntegrationsService;
import io.floci.aws.services.appintegrations.model.EventIntegration;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions {@code AWS::AppIntegrations::EventIntegration}, whose physical ID is its name. A dropped description stays,
 * as after an UpdateEventIntegration without one.
 */
@ApplicationScoped
public class AppIntegrationsCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::AppIntegrations::EventIntegration";

    private final AppIntegrationsService integrations;

    @Inject
    public AppIntegrationsCfnProvisioner(AppIntegrationsService integrations) {
        this.integrations = integrations;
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
        String description = text(values, "Description");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            create(TYPE, name, "DuplicateResourceException", () -> integrations.createEventIntegration(name,
                    description, values.get("EventFilter"), text(values, "EventBridgeBus"), tags, region));
            r.setPhysicalId(name);
        } else {
            String arn = integrations.getEventIntegration(name, region).getEventIntegrationArn();
            change(r, arn, tags, ctx, () -> integrations.updateEventIntegration(name,
                    Optional.ofNullable(description), region));
        }
        r.getAttributes().put("EventIntegrationArn",
                integrations.getEventIntegration(name, region).getEventIntegrationArn());
        settle(r, tags, digest);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        EventIntegration held = integrations.getEventIntegration(physicalId, region);
        return MAPPER.createObjectNode().put("description", held.getDescription());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        integrations.describeEventIntegrationAs(physicalId, text(held, "description"), region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return new LinkedHashMap<>(integrations.listTags(region, arn));
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        integrations.tagResource(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        integrations.untagResource(region, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> integrations.deleteEventIntegration(physicalId, region),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
