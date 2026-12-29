package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.oam.OamService;
import io.floci.aws.services.oam.model.OamLink;
import io.floci.aws.services.oam.model.OamSink;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** CloudWatch Observability Access Manager's sinks and links, whose physical ID is their ARN. */
@ApplicationScoped
public class OamCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String SINK = "AWS::Oam::Sink";
    private static final String LINK = "AWS::Oam::Link";
    private static final TypeReference<Map<String, Object>> STRUCTURE = new TypeReference<>() { };

    private final OamService oam;

    @Inject
    public OamCfnProvisioner(OamService oam) {
        this.oam = oam;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SINK, LINK);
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
            case SINK -> sink(r, values, tags, creates, ctx);
            case LINK -> link(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void sink(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        // OAM has no request that takes the policy away, so one that the template drops stays.
        String policy = values.hasNonNull("Policy") ? values.get("Policy").toString() : null;
        if (creates) {
            r.setPhysicalId(oam.createSink(text(values, "Name"), tags, ctx.region()).getArn());
            putPolicy(r, policy, ctx);
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> putPolicy(r, policy, ctx));
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
    }

    private void putPolicy(StackResource r, String policy, ProvisionContext ctx) {
        if (policy != null && !policy.equals(oam.policyOf(oam.getSink(r.getPhysicalId())))) {
            ctx.requireCall(r, "oam:PutSinkPolicy", MAPPER.createObjectNode()
                    .put("SinkIdentifier", r.getPhysicalId()).put("Policy", policy));
            oam.putSinkPolicy(r.getPhysicalId(), policy);
        }
    }

    private void link(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        List<String> resourceTypes = texts(values, "ResourceTypes");
        Map<String, Object> configuration = values.hasNonNull("LinkConfiguration")
                ? MAPPER.convertValue(values.get("LinkConfiguration"), STRUCTURE) : null;
        if (creates) {
            r.setPhysicalId(oam.createLink(text(values, "SinkIdentifier"), text(values, "LabelTemplate"),
                    resourceTypes, configuration, tags, ctx.region()).getArn());
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> oam.updateLink(r.getPhysicalId(), resourceTypes, configuration, ctx.region()));
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("Label", oam.getLink(r.getPhysicalId()).getLabel());
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        if (!SINK.equals(resourceType)) {
            return oam.getLink(physicalId);
        }
        OamSink sink = oam.getSink(physicalId);
        return MAPPER.<ObjectNode>valueToTree(sink).put("policy", oam.policyOf(sink));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (SINK.equals(resourceType)) {
            oam.restoreSink(MAPPER.convertValue(held, OamSink.class));
        } else {
            oam.restoreLink(MAPPER.convertValue(held, OamLink.class));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return oam.tags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        oam.tag(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        oam.untag(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (SINK.equals(resourceType)) {
                oam.deleteSink(physicalId);
            } else {
                oam.deleteLink(physicalId);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
