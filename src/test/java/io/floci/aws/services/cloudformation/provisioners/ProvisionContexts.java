package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.InlineMocks;
import org.mockito.verification.VerificationMode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return engine;
    }

    /** An update: the prior physical id and the previous template's properties, as the stack hands them over. */
    static ProvisionContext update(String region, String accountId, String stackName,
                                   String priorPhysicalId, String priorProperties) throws Exception {
        return new ProvisionContext(passthroughEngine(), region, accountId, stackName, priorPhysicalId,
                event -> {}, MAPPER.readTree(priorProperties));
    }

    /**
     * An update that fails half way for a caller who may not undo it: the provisioner puts nothing back, and keeps
     * what the rollback of the stack takes to do so. {@code restore} is the call that puts the old state back.
     */
    static void assertUndoIsLeftToTheStack(CfnResourceProvisioner owner, StackResource resource, JsonNode props,
                                           ProvisionContext ctx, Consumer<VerificationMode> restore) {
        CfnHandlerWork mayNotUndo = InlineMocks.inlineMock(CfnHandlerWork.class);
        assertThrows(AwsException.class, () -> owner.provision(resource, props, asking(mayNotUndo, ctx)));

        restore.accept(never());
        assertFalse(resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        assertFalse(resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertTrue(owner.rollbackUpdate(resource));
        restore.accept(times(1));
    }

    /** An update that is refused at its first step has changed nothing, so nothing is asked for to undo it. */
    static void assertUndoIsNotAskedFor(CfnResourceProvisioner owner, StackResource resource, JsonNode props,
                                        ProvisionContext ctx) {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        assertThrows(AwsException.class, () -> owner.provision(resource, props, asking(work, ctx)));

        verify(work, never()).mayUndo(any(), any());
    }

    /** An update that first finishes the rollback of an earlier one does not touch the resource where it may not. */
    static void assertEarlierUndoIsAskedFor(CfnResourceProvisioner owner, StackResource resource, JsonNode props,
                                            ProvisionContext ctx) {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        AwsException refused = new AwsException("AccessDenied", "not authorized", 403);
        when(work.writesAll()).thenReturn(true);
        doThrow(refused).when(work).finishUndo(same(resource), any(), any());

        RuntimeException failure =
                assertThrows(RuntimeException.class, () -> owner.provision(resource, props, asking(work, ctx)));

        assertTrue(failure == refused || failure.getCause() == refused, failure.toString());
        assertTrue(owner.retainsFailedUpdateState(resource));
    }

    /** {@code ctx} for the update after a failed one that was not undone; its former properties are those of both. */
    static ProvisionContext afterAFailedUpdate(ProvisionContext ctx) {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        when(work.writesAll()).thenReturn(true);
        return asking(work, ctx);
    }

    /** {@code ctx} for the update after one that succeeded and whose rollback was skipped. */
    static ProvisionContext afterASkippedRollback(ProvisionContext ctx) {
        return asking(InlineMocks.inlineMock(CfnHandlerWork.class), ctx);
    }

    static ProvisionContext asking(CfnHandlerWork work, ProvisionContext ctx) {
        return new ProvisionContext(ctx.engine(), ctx.region(), ctx.accountId(), ctx.stackName(),
                ctx.priorPhysicalId(), ctx.progress(), ctx.priorProperties(), ctx.changes(),
                ctx.delegatedRoleBoundaryArn(), ctx.priorEngine(), ctx.updatePolicy(), ctx.priorUpdatePolicy(),
                ctx.passedRoles(), work, ctx.updateReplacePolicy());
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
    public static ProvisionContext changing(String type, String priorPhysicalId, JsonNode before, JsonNode after) {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack",
                MAPPER, null), "us-east-1", "000000000000", "my-stack", priorPhysicalId, event -> {}, before,
                PropertyChanges.between(type, true, before, after));
    }

    /** As {@link #changing}, for a stack that goes back to its last stable state, which has {@code after}. */
    public static ProvisionContext goingBack(String type, String priorPhysicalId, JsonNode before, JsonNode after) {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack",
                MAPPER, null), "us-east-1", "000000000000", "my-stack", priorPhysicalId, event -> {}, before,
                PropertyChanges.between(type, true, before, after).goingBack());
    }

    /** A resource of {@code type} named {@code logicalId}, with no attributes yet, as a provisioner receives it. */
    public static StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** A replacement that a failed update could not delete fails no rollback, and the next cleanup deletes it. */
    static void assertLeftToTheCleanup(StackResource r, String physicalId) {
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains(physicalId));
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

    /** {@link #json(String)}, under the name the provisioner tests give a resource's template properties. */
    public static JsonNode props(String json) {
        return json(json);
    }
}
