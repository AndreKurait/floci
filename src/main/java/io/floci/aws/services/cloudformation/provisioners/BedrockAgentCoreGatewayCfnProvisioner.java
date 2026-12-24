package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreGatewayRuleService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreGatewayService;
import io.floci.aws.services.bedrockagentcorecontrol.model.Gateway;
import io.floci.aws.services.bedrockagentcorecontrol.model.GatewayTarget;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the gateways of Bedrock AgentCore, their targets and their rules. The physical ID and {@code Ref} of a
 * gateway are its ID; those of a target and of a rule are the gateway's ID and their own, joined by {@code |}.
 *
 * <p>An update of a gateway replaces its whole configuration, so a property the template drops is reset. One of a
 * target or a rule changes what the template gives and leaves the rest as it is.
 */
@ApplicationScoped
public class BedrockAgentCoreGatewayCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String GATEWAY = "AWS::BedrockAgentCore::Gateway";
    private static final String TARGET = "AWS::BedrockAgentCore::GatewayTarget";
    private static final String RULE = "AWS::BedrockAgentCore::GatewayRule";

    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(Map.of(),
            Set.of("AdvertisedScopeMapping", "CustomParameters", "Metadata", "ParameterValues", "Parameters", "Tags"),
            Set.of(), true, Set.of("Properties"));

    private final BedrockAgentCoreGatewayService gateways;
    private final BedrockAgentCoreGatewayRuleService rules;

    @Inject
    public BedrockAgentCoreGatewayCfnProvisioner(BedrockAgentCoreGatewayService gateways,
                                                 BedrockAgentCoreGatewayRuleService rules) {
        this.gateways = gateways;
        this.rules = rules;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(GATEWAY, TARGET, RULE);
    }

    @Override
    public Map<String, Set<String>> listAttributes() {
        return Map.of(GATEWAY, Set.of("StatusReasons"),
                TARGET, Set.of("StatusReasons", "PrivateEndpointManagedResources"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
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
            case GATEWAY -> gateway(r, values, tags, creates, ctx);
            case TARGET -> target(r, values, creates, ctx);
            case RULE -> rule(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void gateway(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        String region = ctx.region();
        String name = text(values, "Name");
        String authorizer = text(values, "AuthorizerType");
        String role = text(values, "RoleArn");
        String description = text(values, "Description");
        JsonNode settings = api(take(values, "ProtocolConfiguration", "AuthorizerConfiguration", "KmsKeyArn",
                "InterceptorConfigurations", "PolicyEngineConfiguration", "ExceptionLevel", "WafConfiguration",
                "DomainOverride", "WorkloadIdentityTemplateArn"));
        if (creates) {
            create(GATEWAY, name, "ConflictException", () -> r.setPhysicalId(
                    gateways.create(name, authorizer, role, description, settings, tags, null, region)
                            .getGatewayId()));
        } else {
            change(r, gateways.gatewayArn(gateways.get(r.getPhysicalId(), region), region), tags, ctx, () ->
                    gateways.update(r.getPhysicalId(), name, authorizer, role, description, settings, region));
        }
        Gateway gateway = gateways.get(r.getPhysicalId(), region);
        r.getAttributes().put("GatewayIdentifier", gateway.getGatewayId());
        r.getAttributes().put("GatewayArn", gateways.gatewayArn(gateway, region));
        r.getAttributes().put("GatewayUrl", gateway.getGatewayUrl());
        r.getAttributes().put("WorkloadIdentityDetails.WorkloadIdentityArn", gateway.getWorkloadIdentityArn());
        r.getAttributes().put("Status", gateway.getStatus());
        r.getAttributes().put("StatusReasons", "");
        // No web ACL is ever associated with a gateway here.
        r.getAttributes().put("WebAclArn", "");
        r.getAttributes().put("CreatedAt", time(gateway.getCreatedAt()));
        r.getAttributes().put("UpdatedAt", time(gateway.getUpdatedAt()));
    }

    private void target(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String name = text(values, "Name");
        String description = text(values, "Description");
        JsonNode configuration = api(values.path("TargetConfiguration"));
        JsonNode settings = api(take(values, "CredentialProviderConfigurations", "MetadataConfiguration",
                "PrivateEndpoint", "CertificateConfigurations"));
        if (creates) {
            String gateway = gatewayOf(values);
            create(TARGET, name, "ConflictException", () -> r.setPhysicalId(gateway + "|"
                    + gateways.createTarget(gateway, name, configuration, description, settings, null, region)
                            .getTargetId()));
        } else {
            change(r, null, Map.of(), ctx, () -> gateways.updateTarget(parent(r.getPhysicalId()),
                    own(r.getPhysicalId()), name, configuration, description, settings, region));
        }
        String gateway = parent(r.getPhysicalId());
        GatewayTarget target = gateways.getTarget(gateway, own(r.getPhysicalId()), region);
        r.getAttributes().put("TargetId", target.getTargetId());
        r.getAttributes().put("GatewayArn", gateways.gatewayArn(gateways.get(gateway, region), region));
        r.getAttributes().put("ProtocolType", target.protocolType());
        r.getAttributes().put("Status", target.getStatus());
        r.getAttributes().put("StatusReasons", "");
        // A target's tools are never fetched, and no private endpoint is made for it.
        r.getAttributes().put("LastSynchronizedAt", "");
        r.getAttributes().put("PrivateEndpointManagedResources", "");
        r.getAttributes().put("CreatedAt", time(target.getCreatedAt()));
        r.getAttributes().put("UpdatedAt", time(target.getUpdatedAt()));
    }

    private void rule(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = (ObjectNode) api(take(values, "Actions", "Conditions", "Description", "Priority"));
        if (creates) {
            String gateway = gatewayOf(values);
            r.setPhysicalId(gateway + "|" + text(rules.create(gateway, request, region), "ruleId"));
        } else {
            change(r, null, Map.of(), ctx, () ->
                    rules.update(parent(r.getPhysicalId()), own(r.getPhysicalId()), request, region));
        }
        ObjectNode rule = rules.get(parent(r.getPhysicalId()), own(r.getPhysicalId()), region);
        r.getAttributes().put("RuleId", text(rule, "ruleId"));
        r.getAttributes().put("GatewayArn", text(rule, "gatewayArn"));
        r.getAttributes().put("Status", text(rule, "status"));
        r.getAttributes().put("CreatedAt", text(rule, "createdAt"));
        r.getAttributes().put("UpdatedAt", text(rule, "updatedAt"));
    }

    private static JsonNode api(JsonNode declared) {
        return ApiShapeConverter.convert(declared, API_NAMES);
    }

    private static String gatewayOf(JsonNode values) {
        String gateway = text(values, "GatewayIdentifier");
        if (gateway == null) {
            throw new AwsException("ValidationException", "GatewayIdentifier is required", 400);
        }
        return gateway;
    }

    private static String parent(String physicalId) {
        return physicalId.split("\\|", 2)[0];
    }

    private static String own(String physicalId) {
        return physicalId.substring(physicalId.indexOf('|') + 1);
    }

    private static String time(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        if (RULE.equals(resourceType)) {
            return rules.get(parent(physicalId), own(physicalId), region);
        }
        ObjectNode held = MAPPER.createObjectNode();
        if (GATEWAY.equals(resourceType)) {
            Gateway gateway = gateways.get(physicalId, region);
            held.put("name", gateway.getName()).put("authorizerType", gateway.getAuthorizerType())
                    .put("roleArn", gateway.getRoleArn()).put("description", gateway.getDescription());
            return held.set("settings", gateway.getSettings());
        }
        GatewayTarget target = gateways.getTarget(parent(physicalId), own(physicalId), region);
        held.put("name", target.getName()).put("description", target.getDescription());
        held.set("targetConfiguration", target.getTargetConfiguration());
        return held.set("settings", target.getSettings());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        String description = text(held, "description");
        switch (resourceType) {
            case GATEWAY -> gateways.update(physicalId, text(held, "name"), text(held, "authorizerType"),
                    text(held, "roleArn"), description, held.path("settings"), region);
            case TARGET -> gateways.replaceTarget(parent(physicalId), own(physicalId), text(held, "name"),
                    held.path("targetConfiguration"), description, held.path("settings"), region);
            default -> rules.restore(parent(physicalId), own(physicalId), (ObjectNode) held, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return gateways.getTagsByArn(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        gateways.tagByArn(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        gateways.untagByArn(region, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case GATEWAY -> gateways.delete(physicalId, region);
                case TARGET -> gateways.deleteTarget(parent(physicalId), own(physicalId), region);
                case RULE -> rules.delete(parent(physicalId), own(physicalId), region);
                default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
