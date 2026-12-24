package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreHarnessRegistry;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreHarnessRegistry.HarnessView;
import io.floci.aws.services.bedrockagentcorecontrol.model.Harness;
import io.floci.aws.services.bedrockagentcorecontrol.model.HarnessVersion;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the harnesses of Bedrock AgentCore. The physical ID and {@code Ref} are the ARN, the schema's
 * {@code primaryIdentifier}.
 *
 * <p>An update appends a version, as {@code UpdateHarness} does, and so does the rollback of one. A property the
 * template drops stays: "If not specified, the existing value is retained."
 */
@ApplicationScoped
public class BedrockAgentCoreHarnessCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::BedrockAgentCore::Harness";
    private static final String RUNTIME = "Environment.AgentCoreRuntimeEnvironment.";

    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(Map.of(),
            Set.of("AdditionalParams", "AdvertisedScopeMapping", "CustomParameters", "EnvironmentVariables", "Headers",
                    "InputSchema", "Tags"),
            Set.of(), true, Set.of("RetrievalConfig"));

    private final BedrockAgentCoreHarnessRegistry harnesses;

    @Inject
    public BedrockAgentCoreHarnessCfnProvisioner(BedrockAgentCoreHarnessRegistry harnesses) {
        this.harnesses = harnesses;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        boolean stub = begin(r, ctx);
        PropertyChanges changes = ctx.changes(TYPE, props);
        boolean creates = !ctx.isUpdate() || stub || changes.requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(take(values, "HarnessName", "ExecutionRoleArn",
                "Environment", "EnvironmentArtifact", "EnvironmentVariables", "AuthorizerConfiguration", "Model",
                "SystemPrompt", "Tools", "Skills", "AllowedTools", "Hooks", "Memory", "Truncation", "MaxIterations",
                "MaxTokens", "TimeoutSeconds"), API_NAMES);
        if (creates) {
            tags.forEach(request.putObject("tags")::put);
            create(TYPE, text(values, "HarnessName"), "ConflictException", () ->
                    r.setPhysicalId(harnesses.arn(harnesses.create(request, region).harness(), region)));
        } else {
            boolean configured = changes.written().isEmpty() || !ctx.leavesAllBut(TYPE, props, "Tags");
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                // A change of the tags alone makes no version.
                if (configured) {
                    harnesses.update(id(r.getPhysicalId(), region), forUpdate(request), region);
                }
            });
        }
        publish(r, harnesses.get(id(r.getPhysicalId(), region), null, region));
        settle(r, tags, digest);
    }

    /** The members {@code UpdateHarness} can clear are given to it in a wrapper. */
    private static ObjectNode forUpdate(ObjectNode request) {
        for (String member : List.of("environmentArtifact", "authorizerConfiguration", "memory")) {
            JsonNode value = request.get(member);
            if (value != null) {
                request.set(member, MAPPER.createObjectNode().set("optionalValue", value));
            }
        }
        return request;
    }

    private static void publish(StackResource r, HarnessView view) {
        Harness harness = view.harness();
        JsonNode runtime = view.version().getConfiguration().path("environment").path("agentCoreRuntimeEnvironment");
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("HarnessId", harness.getHarnessId());
        r.getAttributes().put("Status", harness.getStatus());
        r.getAttributes().put("Version", view.version().getVersion());
        r.getAttributes().put("CreatedAt", harness.getCreatedAt().truncatedTo(ChronoUnit.SECONDS).toString());
        r.getAttributes().put("UpdatedAt", harness.getUpdatedAt().truncatedTo(ChronoUnit.SECONDS).toString());
        for (String name : List.of("Arn", "Id", "Name")) {
            r.getAttributes().put(RUNTIME + "AgentRuntime" + name, text(runtime, "agentRuntime" + name));
        }
        // No memory is made for a harness here.
        r.getAttributes().put("Memory.ManagedMemoryConfiguration.Arn", "");
    }

    private String id(String arn, String region) {
        return harnesses.getByArn(region, arn).getHarnessId();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        HarnessVersion version = harnesses.get(id(physicalId, region), null, region).version();
        return MAPPER.createObjectNode().put("executionRoleArn", version.getExecutionRoleArn())
                .set("configuration", version.getConfiguration());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        String id = id(physicalId, region);
        HarnessVersion current = harnesses.get(id, null, region).version();
        String role = text(held, "executionRoleArn");
        if (!role.equals(current.getExecutionRoleArn())
                || !held.path("configuration").equals(MAPPER.valueToTree(current.getConfiguration()))) {
            harnesses.restore(id, role, (ObjectNode) held.path("configuration"), region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return harnesses.getTagsByArn(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        harnesses.tagByArn(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        harnesses.untagByArn(region, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> harnesses.delete(id(physicalId, region), region),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
