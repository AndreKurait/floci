package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.AwsRefusals;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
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
                new CfnDynamicReferences(null, null, MAPPER), null);
        return dispatcher.provision(previous.getLogicalId(), previous.getResourceType(), props, ctx.engine(),
                ctx.region(), ctx.accountId(), ctx.stackName(), previous.getPhysicalId(), previous.getAttributes(),
                ctx.progress(), ctx.priorProperties(), ctx.changes(), ctx.delegatedRoleBoundaryArn(),
                ctx.priorEngine(), ctx.callerPrincipalArn());
    }

    /** What {@link #provisionUpdate} makes of {@code previous}, a resource of {@link #standalone}'s stack. */
    static StackResource updated(CfnResourceProvisioner owner, StackResource previous, JsonNode before,
                                 JsonNode after) {
        return provisionUpdate(owner, previous, after, standalone(previous.getPhysicalId(), before));
    }

    /**
     * What {@code owner}, which has one type, itself makes of {@code properties}, without the dispatcher around it, so
     * that a failure is thrown: a create when {@code before} is null, otherwise an update of {@code physicalId}.
     */
    static StackResource provisioned(CfnResourceProvisioner owner, String physicalId, String properties,
                                     String before) {
        StackResource resource = resource(owner.resourceTypes().iterator().next(), "Resource");
        resource.setPhysicalId(before == null ? null : physicalId);
        owner.provision(resource, json(properties),
                standalone(resource.getPhysicalId(), before == null ? null : json(before)));
        return resource;
    }

    /** A create with {@code properties}, which {@code owner} takes, is refused once {@code readOnly} is set as well. */
    static void assertReadOnlyRefused(CfnResourceProvisioner owner, String properties, String readOnly) {
        String set = ((ObjectNode) json(properties)).put(readOnly, "mine").toString();
        AwsRefusals.assertRefused("InvalidRequest",
                readOnly + " is a ReadOnly property which cannot be specified in the template",
                () -> provisioned(owner, null, set, null));
    }

    /** The dispatcher's stub, held by a stack from before {@code type} had a provisioner. */
    static StackResource stub(String type, String logicalId) {
        StackResource stub = new StackResource();
        stub.setLogicalId(logicalId);
        stub.setResourceType(type);
        stub.setPhysicalId(logicalId + "-0a1b2c3d");
        stub.setAttributes(new HashMap<>(Map.of("Arn", CfnResourceDispatcher.stubArn("us-east-1", logicalId))));
        return stub;
    }

    /** The resource {@code Thing} of {@code type} as {@code owner} makes it for {@code my-stack} in us-east-1. */
    static StackResource provisionCreate(CfnResourceProvisioner owner, String type, String properties) {
        StackResource r = resource(type, null, Map.of());
        owner.provision(r, json(properties), standalone(null, null));
        return r;
    }

    /** An update of what {@link #provisionCreate} made, from {@code priorProperties} to {@code properties}. */
    static StackResource provisionUpdate(CfnResourceProvisioner owner, StackResource previous, String priorProperties,
                                         String properties) {
        return provisionUpdate(owner, previous, json(properties),
                standalone(previous.getPhysicalId(), json(priorProperties)));
    }

    /** Ends the stack update that made {@code updated}: committed, or rolled back. Neither leaves a snapshot. */
    static void settle(CfnResourceProvisioner owner, StackResource updated, boolean committed) {
        if (committed) {
            owner.completeUpdate(updated);
        } else {
            assertTrue(owner.rollbackUpdate(updated));
        }
        assertTrue(updated.getAttributes().keySet().stream().noneMatch(name -> name.endsWith("Snapshot")));
    }

    /**
     * A context over a real standalone engine in us-east-1 for stack {@code my-stack}: a create when
     * {@code priorPhysicalId} is null, otherwise an update from {@code priorProperties}, which may be null.
     */
    public static ProvisionContext standalone(String priorPhysicalId, JsonNode priorProperties) {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack",
                MAPPER, null), "us-east-1", "000000000000", "my-stack", priorPhysicalId, event -> {}, priorProperties);
    }

    /** The resource {@code Thing} as a stack holds it, without a physical id before its create. */
    static StackResource resource(String type, String physicalId, Map<String, String> attributes) {
        StackResource r = new StackResource();
        r.setLogicalId("Thing");
        r.setResourceType(type);
        r.setPhysicalId(physicalId);
        r.setAttributes(new HashMap<>(attributes));
        return r;
    }

    /** A resource of {@code type} named {@code logicalId}, with no attributes yet, as a provisioner receives it. */
    public static StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** Tags in the order given, as key and value pairs: {@code tags("team", "data", "stage", "prod")}. */
    public static Map<String, String> tags(String... keysAndValues) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            tags.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return tags;
    }

    /** {@code text} parsed as JSON, for template properties written into a test. */
    public static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(text, e);
        }
    }
}
