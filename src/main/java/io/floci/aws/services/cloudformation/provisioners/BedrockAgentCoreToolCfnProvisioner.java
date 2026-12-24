package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreToolsService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the custom browsers, browser profiles and custom code interpreters of Bedrock AgentCore. Every property
 * but the tags is create-only.
 *
 * <p>The physical ID and {@code Ref} are the ID, the schema's {@code primaryIdentifier}, as for an AgentCore runtime.
 * The template reference's prose gives the ARN for {@code Ref}.
 */
@ApplicationScoped
public class BedrockAgentCoreToolCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String BROWSER = "AWS::BedrockAgentCore::BrowserCustom";
    private static final String PROFILE = "AWS::BedrockAgentCore::BrowserProfile";
    private static final String INTERPRETER = "AWS::BedrockAgentCore::CodeInterpreterCustom";

    private static final String CONFLICT = "ConflictException";

    private final BedrockAgentCoreToolsService tools;

    @Inject
    public BedrockAgentCoreToolCfnProvisioner(BedrockAgentCoreToolsService tools) {
        this.tools = tools;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BROWSER, PROFILE, INTERPRETER);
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
            case BROWSER -> browser(r, values, tags, creates, ctx);
            case PROFILE -> profile(r, values, tags, creates, ctx);
            case INTERPRETER -> interpreter(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void browser(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = request(take(values, "Name", "Description", "NetworkConfiguration", "RecordingConfig",
                    "BrowserSigning", "ExecutionRoleArn"), tags);
            rename(request, "recordingConfig", "recording");
            certificates(values, request);
            ArrayNode policies = MAPPER.createArrayNode();
            for (JsonNode declared : values.path("EnterprisePolicies")) {
                ObjectNode policy = (ObjectNode) ApiShapeConverter.convert(declared,
                        ApiShapeConverter.OMIT_NULL_PROPERTIES);
                policy.set("location", MAPPER.createObjectNode().set("s3", policy.get("location")));
                policies.add(policy);
            }
            if (!policies.isEmpty()) {
                request.set("enterprisePolicies", policies);
            }
            create(BROWSER, text(values, "Name"), CONFLICT, () ->
                    r.setPhysicalId(text(tools.createBrowser(request, ctx.region()), "browserId")));
        }
        ObjectNode browser = tools.getBrowser(r.getPhysicalId(), ctx.region());
        String arn = text(browser, "browserArn");
        retagged(r, arn, tags, creates, ctx);
        r.getAttributes().put("BrowserArn", arn);
        r.getAttributes().put("BrowserId", r.getPhysicalId());
        r.getAttributes().put("FailureReason", "");
        publish(r, browser);
    }

    private void profile(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                         ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = request(take(values, "Name", "Description"), tags);
            create(PROFILE, text(values, "Name"), CONFLICT, () ->
                    r.setPhysicalId(text(tools.createBrowserProfile(request, ctx.region()), "profileId")));
        }
        ObjectNode profile = tools.getBrowserProfile(r.getPhysicalId(), ctx.region());
        String arn = text(profile, "profileArn");
        retagged(r, arn, tags, creates, ctx);
        r.getAttributes().put("ProfileArn", arn);
        r.getAttributes().put("ProfileId", r.getPhysicalId());
        // No browser session is ever saved to a profile here.
        r.getAttributes().put("LastSavedAt", "");
        r.getAttributes().put("LastSavedBrowserId", "");
        r.getAttributes().put("LastSavedBrowserSessionId", "");
        publish(r, profile);
    }

    private void interpreter(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        if (creates) {
            ObjectNode request = request(take(values, "Name", "Description", "NetworkConfiguration",
                    "ExecutionRoleArn"), tags);
            certificates(values, request);
            create(INTERPRETER, text(values, "Name"), CONFLICT, () ->
                    r.setPhysicalId(text(tools.createCodeInterpreter(request, ctx.region()), "codeInterpreterId")));
        }
        ObjectNode interpreter = tools.getCodeInterpreter(r.getPhysicalId(), ctx.region());
        String arn = text(interpreter, "codeInterpreterArn");
        retagged(r, arn, tags, creates, ctx);
        r.getAttributes().put("CodeInterpreterArn", arn);
        r.getAttributes().put("CodeInterpreterId", r.getPhysicalId());
        r.getAttributes().put("FailureReason", "");
        publish(r, interpreter);
    }

    private static ObjectNode request(ObjectNode declared, Map<String, String> tags) {
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(declared, ApiShapeConverter.OMIT_NULL_PROPERTIES);
        if (!tags.isEmpty()) {
            tags.forEach(request.putObject("tags")::put);
        }
        return request;
    }

    private static void certificates(JsonNode values, ObjectNode request) {
        for (JsonNode certificate : values.path("Certificates")) {
            request.withArray("certificates").addObject().putObject("location").putObject("secretsManager")
                    .put("secretArn", text(certificate.path("CertificateLocation"), "SecretArn"));
        }
    }

    private void retagged(StackResource r, String arn, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        if (!creates) {
            change(r, arn, tags, ctx, () -> { });
        }
    }

    private static void publish(StackResource r, ObjectNode tool) {
        r.getAttributes().put("Status", text(tool, "status"));
        r.getAttributes().put("CreatedAt", text(tool, "createdAt"));
        r.getAttributes().put("LastUpdatedAt", text(tool, "lastUpdatedAt"));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return MAPPER.createObjectNode();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        // an update changes the tags alone
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return tools.getTagsByArn(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        tools.tagByArn(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        tools.untagByArn(region, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case BROWSER -> tools.deleteBrowser(physicalId, null, region);
                case PROFILE -> tools.deleteBrowserProfile(physicalId, null, region);
                case INTERPRETER -> tools.deleteCodeInterpreter(physicalId, null, region);
                default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
