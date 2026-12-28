package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.xray.XrayService;
import io.floci.aws.services.xray.model.SamplingRule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Provisions the sampling rules of X-Ray. */
@ApplicationScoped
public class XrayCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String RULE = "AWS::XRay::SamplingRule";

    private final XrayService xray;

    @Inject
    public XrayCfnProvisioner(XrayService xray) {
        this.xray = xray;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(RULE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(RULE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String region = ctx.region();
        ObjectNode rule = structure(values(r, props, ctx), "SamplingRule");
        String name = text(rule, "RuleName");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A rule's name is part of its ARN, so a rule with another name is another rule.
        if (creates || (name != null && !name.equals(nameOf(r.getPhysicalId())))) {
            if (name != null && find(name, region).isPresent()) {
                throw CfnExceptions.alreadyExists(RULE, name);
            }
            ctx.requireCreate(r, props);
            rule.putIfAbsent("Version", MAPPER.getNodeFactory().numberNode(1));
            ObjectNode request = MAPPER.createObjectNode();
            request.set("SamplingRule", rule);
            request.set("Tags", list(tags));
            r.setPhysicalId(xray.createSamplingRule(request, region).getRuleArn());
        } else {
            ObjectNode request = MAPPER.createObjectNode();
            request.set("SamplingRuleUpdate", rule.put("RuleName", nameOf(r.getPhysicalId())));
            change(r, r.getPhysicalId(), tags, ctx, () -> xray.updateSamplingRule(request, region));
        }
        r.getAttributes().put("RuleARN", r.getPhysicalId());
        settle(r, tags, digest);
    }

    private static String nameOf(String arn) {
        return AwsArnUtils.parse(arn).resourceAfterType();
    }

    private Optional<SamplingRule> find(String name, String region) {
        return xray.samplingRules(region).stream().filter(rule -> name.equals(rule.getRuleName())).findFirst();
    }

    private static ArrayNode list(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String name = nameOf(physicalId);
        if (find(name, region).isPresent()) {
            xray.deleteSamplingRule(MAPPER.createObjectNode().put("RuleName", name), region);
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return find(nameOf(physicalId), region).orElseThrow(() -> new AwsException(
                "ResourceNotFoundException", "Sampling rule " + physicalId + " does not exist.", 404));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        requireHeld(resourceType, physicalId, region);
        xray.restoreSamplingRule(MAPPER.convertValue(held, SamplingRule.class), region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return xray.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceARN", arn);
        request.set("Tags", list(tags));
        xray.tagResource(request, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceARN", arn);
        keys.forEach(request.putArray("TagKeys")::add);
        xray.untagResource(request, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
