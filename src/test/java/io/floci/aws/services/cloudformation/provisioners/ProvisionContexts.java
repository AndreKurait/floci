package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Contexts for provisioner unit tests that need no real intrinsic resolution: a mocked engine that
 * hands scalars back as text and nodes back unchanged, and an update context carrying the previous
 * template's properties, as the stack hands them over.
 */
public final class ProvisionContexts {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private ProvisionContexts() {
    }

    /**
     * Scalar properties only: intrinsic resolution (Ref/GetAtt) is the engine's job and is covered by
     * its own tests, so a passthrough keeps a provisioner test a true isolated unit test.
     */
    public static CloudFormationTemplateEngine passthroughEngine() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolvePropertyShape(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return engine;
    }

    /** An update: the prior physical id and the previous template's properties, as the stack hands them over. */
    static ProvisionContext update(String region, String accountId, String stackName,
                                   String priorPhysicalId, String priorProperties) throws Exception {
        return new ProvisionContext(passthroughEngine(), region, accountId, stackName, priorPhysicalId,
                event -> {}, MAPPER.readTree(priorProperties));
    }

    /**
     * Runs an update through the dispatcher with {@code owner} as the only provisioner, so the engine's
     * replacement decision is exercised and not only the provisioner's own update branch.
     */
    static StackResource provisionUpdate(CfnResourceProvisioner owner, StackResource previous, JsonNode props,
                                         ProvisionContext ctx) {
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
                new CloudFormationResourceRegistry(List.of(owner)),
                new CfnDynamicReferences(null, MAPPER), null, CfnResourceAccesses.unchecked());
        return dispatcher.provision(previous.getLogicalId(), previous.getResourceType(), props, ctx.engine(),
                ctx.region(), ctx.accountId(), ctx.stackName(), previous.getPhysicalId(), previous.getAttributes(),
                ctx.progress(), ctx.priorProperties(), ctx.changes(), ctx.delegatedRoleBoundaryArn(),
                ctx.priorEngine());
    }

    /**
     * A context over a real standalone engine in us-east-1 for stack {@code my-stack}: a create when
     * {@code priorPhysicalId} is null, otherwise an update from {@code priorProperties}, which may be null.
     */
    public static ProvisionContext standalone(String priorPhysicalId, JsonNode priorProperties) {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack",
                MAPPER, null), "us-east-1", "000000000000", "my-stack", priorPhysicalId, event -> {}, priorProperties);
    }

    /** As {@link #standalone}, for an update of which the stack says what it changes, as a stack's own does. */
    static ProvisionContext changing(String type, String priorPhysicalId, JsonNode before, JsonNode after) {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack",
                MAPPER, null), "us-east-1", "000000000000", "my-stack", priorPhysicalId, event -> {}, before,
                PropertyChanges.between(type, true, before, after));
    }

    /** A resource of {@code type} named {@code logicalId}, with no attributes yet, as a provisioner receives it. */
    public static StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** {@code text} parsed as JSON, for template properties written into a test. */
    public static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(text, e);
        }
    }

    /** {@link #json(String)}, under the name the provisioner tests give a resource's template properties. */
    public static JsonNode props(String json) {
        return json(json);
    }
}
