package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Batch CFN provisioner in isolation, with only {@link BatchService} mocked. */
class BatchCfnProvisionerTest {

    private static final String CE_ARN =
            "arn:aws:batch:us-east-1:000000000000:compute-environment/my-stack-Compute-ab12cd";
    private static final String JQ_ARN =
            "arn:aws:batch:us-east-1:000000000000:job-queue/my-stack-Queue-ab12cd";
    private static final String SP_ARN =
            "arn:aws:batch:us-east-1:000000000000:scheduling-policy/fair";
    private static final String JD_ARN =
            "arn:aws:batch:us-east-1:000000000000:job-definition/my-stack-Definition-ab12cd:1";

    private final BatchService batch = mock(BatchService.class);
    private final BatchCfnProvisioner provisioner = new BatchCfnProvisioner(batch,
            CfnResourceAccesses.unchecked());
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        // The engine is a collaborator; these cases use scalar properties and flat objects, so a
        // pass-through stub keeps this a true isolated unit test.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setResourceType(type);
        r.setLogicalId(logicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ObjectNode describeWith(String key, String arn) {
        ObjectNode out = mapper.createObjectNode();
        out.putArray(key).addObject().put("arn", arn);
        return out;
    }

    private ObjectNode describeEmpty(String key) {
        ObjectNode out = mapper.createObjectNode();
        out.putArray(key);
        return out;
    }

    // ── create ───────────────────────────────────────────────────────────────

    @Test
    void computeEnvironmentSetsPhysicalIdAndTheSchemaAttribute() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN));
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "envy");
        props.put("Type", "MANAGED");

        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createComputeEnvironment(req.capture(), anyString());
        assertEquals("envy", req.getValue().path("computeEnvironmentName").asString());
        assertEquals("MANAGED", req.getValue().path("type").asString());
        // Ref resolves to the physical id, and ComputeEnvironmentArn is the type's only
        // top-level read-only property in the registry schema.
        assertEquals(CE_ARN, r.getPhysicalId());
        assertEquals(CE_ARN, r.getAttributes().get("ComputeEnvironmentArn"));
        assertEquals("envy", r.getAttributes().get("ComputeEnvironmentName"));
    }

    @Test
    void jobQueueCarriesPriorityAndComputeEnvironmentOrder() {
        when(batch.createJobQueue(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobQueueArn", JQ_ARN));
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "7");
        props.putArray("ComputeEnvironmentOrder").addObject()
                .put("Order", 1).put("ComputeEnvironment", CE_ARN);

        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createJobQueue(req.capture(), anyString());
        assertEquals(7, req.getValue().path("priority").asInt());
        assertEquals(CE_ARN,
                req.getValue().path("computeEnvironmentOrder").get(0).path("computeEnvironment").asString());
        assertEquals(JQ_ARN, r.getAttributes().get("JobQueueArn"));
    }

    @Test
    void jobDefinitionDefaultsTypeToContainer() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN).put("revision", 1));
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "def");
        props.put("Type", "container");
        props.putObject("ContainerProperties").put("Image", "busybox");

        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).registerJobDefinition(req.capture(), anyString());
        assertEquals("container", req.getValue().path("type").asString());
        assertEquals("busybox", req.getValue().path("containerProperties").path("image").asString());
        assertEquals(JD_ARN, r.getAttributes().get("JobDefinitionArn"));
    }

    // ── update ───────────────────────────────────────────────────────────────

    private ProvisionContext updateCtx(String priorPhysicalId) {
        return updateCtx(priorPhysicalId, null);
    }

    private ProvisionContext updateCtx(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorPhysicalId, event -> { },
                priorProperties);
    }

    @Test
    void updatingAComputeEnvironmentUpdatesInPlaceInsteadOfCreatingAgain() {
        // createComputeEnvironment rejects a duplicate name, so the second UpdateStack used to
        // fail the whole stack rather than update the environment.
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "envy");
        props.put("Type", "MANAGED");
        props.put("State", "DISABLED");

        provisioner.provision(r, props, updateCtx(CE_ARN));

        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).updateComputeEnvironment(update.capture());
        verify(batch, never()).createComputeEnvironment(any(), anyString());
        assertEquals(CE_ARN, update.getValue().path("computeEnvironment").asString());
        assertEquals("DISABLED", update.getValue().path("state").asString());
        assertEquals(CE_ARN, r.getPhysicalId(), "an in-place update keeps the physical id");
    }

    @Test
    void updatingAJobQueueReconcilesItsDeclaredTags() {
        // JobQueue tags are tag-updatable, so a kept queue is driven to the template's set: the
        // dropped key is untagged, the new one tagged, through the same tag actions the API serves.
        when(batch.listTagsForResource(JQ_ARN)).thenReturn(Map.of("team", "a", "stale", "x"));
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "9");
        props.putObject("Tags").put("team", "a").put("tier", "gold");

        TagFixtures.gave(r, "stale");
        provisioner.provision(r, props, updateCtx(JQ_ARN));

        verify(batch).untagResource(JQ_ARN, List.of("stale"));
        verify(batch).tagResource(JQ_ARN, Map.of("tier", "gold"));
    }

    @Test
    void updatingAJobQueueWithoutDeclaredTagsLeavesItsTagsAlone() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "9");

        when(batch.listTagsForResource(JQ_ARN)).thenReturn(Map.of("by-hand", "x"));
        provisioner.provision(r, props, updateCtx(JQ_ARN));

        verify(batch, never()).untagResource(anyString(), any());
        verify(batch, never()).tagResource(anyString(), any());
    }

    @Test
    void updatingAJobQueueUpdatesInPlace() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "9");

        provisioner.provision(r, props, updateCtx(JQ_ARN));

        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).updateJobQueue(update.capture());
        verify(batch, never()).createJobQueue(any(), anyString());
        assertEquals(9, update.getValue().path("priority").asInt());
        assertEquals(JQ_ARN, r.getPhysicalId());
    }

    @Test
    void anotherTypeReplacesAJobQueueThatCloudFormationNamed() {
        when(batch.createJobQueue(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobQueueArn", JQ_ARN + "-new"));
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");

        provisioner.provision(r, queueOfType(null, "EKS"), updateCtx(JQ_ARN, queueOfType(null, "ECS")));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createJobQueue(request.capture(), anyString());
        assertNotEquals("queue", JsonNodes.asText(request.getValue().path("jobQueueName")));
        assertEquals("EKS", JsonNodes.asText(request.getValue().path("jobQueueType")));
        verify(batch, never()).updateJobQueue(any());
        assertEquals(JQ_ARN, provisioner.updateCleanupPhysicalId(r), "the displaced queue is owed a delete");
    }

    @Test
    void anotherTypeIsRefusedForAJobQueueThatKeepsItsOwnName() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ProvisionContext ctx = updateCtx(JQ_ARN, queueOfType("queue", "ECS"));

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, queueOfType("queue", "EKS"), ctx));

        assertTrue(refused.getMessage().contains("custom-named resource requires replacing"), refused.getMessage());
        verify(batch, never()).createJobQueue(any(), anyString());
        verify(batch, never()).updateJobQueue(any());
    }

    private ObjectNode queueOfType(String name, String type) {
        ObjectNode props = mapper.createObjectNode().put("Priority", "1").put("JobQueueType", type);
        if (name != null) {
            props.put("JobQueueName", name);
        }
        return props;
    }

    private ObjectNode queueSettingsProps() {
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "7");
        props.put("SchedulingPolicyArn", SP_ARN);
        ObjectNode action = props.putArray("JobStateTimeLimitActions").addObject();
        action.put("Action", "CANCEL").put("MaxTimeSeconds", 900).put("Reason", "waited too long");
        action.put("State", "RUNNABLE");
        props.putArray("ServiceEnvironmentOrder").addObject().put("Order", 2).put("ServiceEnvironment", "se-1");
        return props;
    }

    private void assertQueueSettings(JsonNode request) {
        assertEquals(SP_ARN, request.path("schedulingPolicyArn").asString());
        JsonNode action = request.path("jobStateTimeLimitActions").get(0);
        assertEquals("CANCEL", action.path("action").asString());
        assertEquals(900, action.path("maxTimeSeconds").asInt());
        assertEquals("waited too long", action.path("reason").asString());
        assertEquals("RUNNABLE", action.path("state").asString());
        JsonNode order = request.path("serviceEnvironmentOrder").get(0);
        assertEquals(2, order.path("order").asInt());
        assertEquals("se-1", order.path("serviceEnvironment").asString());
    }

    @Test
    void jobQueueCreateCarriesItsSchedulingPolicyTimeLimitActionsAndServiceEnvironmentOrder() {
        when(batch.createJobQueue(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobQueueArn", JQ_ARN));

        provisioner.provision(resource("AWS::Batch::JobQueue", "Queue"), queueSettingsProps(), ctx());

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createJobQueue(req.capture(), anyString());
        assertQueueSettings(req.getValue());
    }

    @Test
    void jobQueueCreateSendsNoneOfThemWhenTheTemplateDeclaresNone() {
        when(batch.createJobQueue(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobQueueArn", JQ_ARN));
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "7");

        provisioner.provision(resource("AWS::Batch::JobQueue", "Queue"), props, ctx());

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createJobQueue(req.capture(), anyString());
        assertFalse(req.getValue().has("schedulingPolicyArn"));
        assertFalse(req.getValue().has("jobStateTimeLimitActions"));
        assertFalse(req.getValue().has("serviceEnvironmentOrder"));
    }

    @Test
    void updatingAJobQueueSendsTheDeclaredSchedulingPolicyTimeLimitActionsAndServiceEnvironmentOrder() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");

        provisioner.provision(r, queueSettingsProps(), updateCtx(JQ_ARN));

        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).updateJobQueue(update.capture());
        assertQueueSettings(update.getValue());
    }

    @Test
    void updatingAJobQueueLeavesWhatTheTemplateNoLongerDeclaresAsItIs() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "7");

        provisioner.provision(r, props, updateCtx(JQ_ARN));

        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).updateJobQueue(update.capture());
        assertFalse(update.getValue().has("schedulingPolicyArn"));
        assertFalse(update.getValue().has("jobStateTimeLimitActions"));
        assertFalse(update.getValue().has("serviceEnvironmentOrder"));
    }

    @Test
    void anExplicitlyEmptyListIsSentSoItClearsTheStoredOne() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "7");
        props.putArray("JobStateTimeLimitActions");

        provisioner.provision(r, props, updateCtx(JQ_ARN));

        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).updateJobQueue(update.capture());
        assertTrue(update.getValue().path("jobStateTimeLimitActions").isArray());
        assertEquals(0, update.getValue().path("jobStateTimeLimitActions").size());
    }

    @Test
    void renamingAComputeEnvironmentCreatesRatherThanUpdates() {
        // The name is createOnly, so a changed name is a replacing update: it still arrives with a
        // prior physical id, but must create a new entity rather than mutate one that has that name.
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN + "-new"));
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "renamed");
        props.put("Type", "MANAGED");

        provisioner.provision(r, props, updateCtx(CE_ARN));

        verify(batch).createComputeEnvironment(any(), anyString());
        verify(batch, never()).updateComputeEnvironment(any());
        assertEquals(CE_ARN + "-new", r.getPhysicalId());
    }

    @Test
    void anUnnamedComputeEnvironmentKeepsItsGeneratedNameAcrossUpdates() {
        // The defect this guards: generating unconditionally gave an unnamed resource a fresh
        // random name on every update, creating a second environment and orphaning the first.
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "my-stack-Compute-ab12cd");

        provisioner.provision(r, mapper.createObjectNode().put("Type", "MANAGED"), updateCtx(CE_ARN));

        verify(batch).updateComputeEnvironment(any());
        verify(batch, never()).createComputeEnvironment(any(), anyString());
    }

    @Test
    void anUnnamedResourceRecoversItsNameFromThePriorArn() {
        // Stacks provisioned before the name attribute was recorded still have to update in place
        // rather than create a duplicate.
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");

        provisioner.provision(r, mapper.createObjectNode().put("Priority", "1"), updateCtx(JQ_ARN));

        verify(batch).updateJobQueue(any());
        verify(batch, never()).createJobQueue(any(), anyString());
    }

    @Test
    void updatingAJobDefinitionRegistersANewRevisionUnderTheSameName() {
        // AWS updates a job definition by recording a new revision, which is what
        // registerJobDefinition already does, so there is no separate update call.
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN).put("revision", 2));
        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        r.getAttributes().put("JobDefinitionName", "def");
        ObjectNode props = mapper.createObjectNode();
        props.put("Type", "container");
        props.putObject("ContainerProperties").put("Image", "busybox");

        provisioner.provision(r, props, updateCtx(JD_ARN));

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).registerJobDefinition(req.capture(), anyString());
        assertEquals("def", req.getValue().path("jobDefinitionName").asString());
    }

    // ── job definition settings ──────────────────────────────────────────────

    private static final String CONSUMABLE_ARN =
            "arn:aws:batch:us-east-1:000000000000:consumable-resource/licenses";

    private ObjectNode ecsDefinitionProps() {
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "def");
        props.put("Type", "container");
        props.put("SchedulingPriority", 5);
        props.put("PropagateTags", true);
        ObjectNode task = props.putObject("EcsProperties").putArray("TaskProperties").addObject();
        task.put("ExecutionRoleArn", "arn:aws:iam::000000000000:role/exec");
        task.put("EnableExecuteCommand", true);
        ObjectNode container = task.putArray("Containers").addObject();
        container.put("Name", "main").put("Image", "busybox");
        container.putObject("LogConfiguration").put("LogDriver", "awslogs")
                .putObject("Options").put("awslogs-group", "jobs");
        ObjectNode consumable = props.putObject("ConsumableResourceProperties")
                .putArray("ConsumableResourceList").addObject();
        consumable.put("ConsumableResource", CONSUMABLE_ARN).put("Quantity", 2);
        return props;
    }

    private JsonNode registeredRequest() {
        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).registerJobDefinition(req.capture(), anyString());
        return req.getValue();
    }

    private void assertEcsDefinitionSettings(JsonNode request) {
        assertFalse(request.has("containerProperties"), "an ECS definition has no container of its own");
        JsonNode task = request.path("ecsProperties").path("taskProperties").get(0);
        assertEquals("arn:aws:iam::000000000000:role/exec", task.path("executionRoleArn").asString());
        assertTrue(task.path("enableExecuteCommand").asBoolean());
        JsonNode container = task.path("containers").get(0);
        assertEquals("busybox", container.path("image").asString());
        assertEquals("awslogs", container.path("logConfiguration").path("logDriver").asString());
        assertEquals("jobs", container.path("logConfiguration").path("options").path("awslogs-group").asString(),
                "the keys of a log options map are the template's own");
        JsonNode resource = request.path("consumableResourceProperties").path("consumableResourceList").get(0);
        assertEquals(CONSUMABLE_ARN, resource.path("consumableResource").asString());
        assertEquals(2, resource.path("quantity").asInt());
        assertEquals(5, request.path("schedulingPriority").asInt());
        assertTrue(request.path("propagateTags").asBoolean());
    }

    @Test
    void jobDefinitionCreateCarriesItsEcsPropertiesConsumableResourcesPriorityAndTagPropagation() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN).put("revision", 1));

        provisioner.provision(resource("AWS::Batch::JobDefinition", "Definition"), ecsDefinitionProps(), ctx());

        assertEcsDefinitionSettings(registeredRequest());
    }

    @Test
    void updatingAJobDefinitionCarriesTheSameSettingsIntoTheNewRevision() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN + "-r2"));
        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        r.getAttributes().put("JobDefinitionName", "def");

        provisioner.provision(r, ecsDefinitionProps(), updateCtx(JD_ARN));

        assertEcsDefinitionSettings(registeredRequest());
    }

    @Test
    void jobDefinitionSendsNoneOfTheSettingsTheTemplateDoesNotDeclare() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN).put("revision", 1));
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "def");
        props.put("Type", "container");
        props.putObject("ContainerProperties").put("Image", "busybox");

        provisioner.provision(resource("AWS::Batch::JobDefinition", "Definition"), props, ctx());

        JsonNode request = registeredRequest();
        for (String member : new String[] {"ecsProperties", "eksProperties", "nodeProperties",
                "consumableResourceProperties", "schedulingPriority", "propagateTags"}) {
            assertFalse(request.has(member), member + " was not declared");
        }
    }

    @Test
    void jobDefinitionCarriesItsEksPropertiesWithTheNamesOfLabelsAndLimitsIntact() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN).put("revision", 1));
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "def");
        props.put("Type", "container");
        ObjectNode pod = props.putObject("EksProperties").putObject("PodProperties");
        pod.put("DnsPolicy", "ClusterFirst");
        pod.putObject("Metadata").putObject("Labels").put("App", "etl");
        ObjectNode container = pod.putArray("Containers").addObject();
        container.put("Image", "busybox");
        ObjectNode resources = container.putObject("Resources");
        resources.putObject("Limits").put("nvidia.com/gpu", "1");
        resources.putObject("Requests").put("cpu", "1");

        provisioner.provision(resource("AWS::Batch::JobDefinition", "Definition"), props, ctx());

        JsonNode eksPod = registeredRequest().path("eksProperties").path("podProperties");
        assertEquals("ClusterFirst", eksPod.path("dnsPolicy").asString());
        assertEquals("etl", eksPod.path("metadata").path("labels").path("App").asString());
        JsonNode eksResources = eksPod.path("containers").get(0).path("resources");
        assertEquals("1", eksResources.path("limits").path("nvidia.com/gpu").asString());
        assertEquals("1", eksResources.path("requests").path("cpu").asString());
    }

    @Test
    void jobDefinitionCarriesItsNodePropertiesInTheShapeTheServiceReads() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN).put("revision", 1));
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "def");
        props.put("Type", "multinode");
        ObjectNode nodes = props.putObject("NodeProperties");
        nodes.put("NumNodes", 2).put("MainNode", 0);
        ObjectNode range = nodes.putArray("NodeRangeProperties").addObject();
        range.put("TargetNodes", "0:1");
        range.putObject("Container").put("Image", "busybox").putArray("Command").add("echo");
        range.putObject("ConsumableResourceProperties").putArray("ConsumableResourceList").addObject()
                .put("ConsumableResource", "seats").put("Quantity", 2);

        provisioner.provision(resource("AWS::Batch::JobDefinition", "Definition"), props, ctx());

        JsonNode request = registeredRequest();
        assertFalse(request.has("containerProperties"));
        JsonNode sent = request.path("nodeProperties");
        assertEquals(2, sent.path("numNodes").asInt());
        assertEquals(0, sent.path("mainNode").asInt());
        JsonNode sentRange = sent.path("nodeRangeProperties").get(0);
        assertEquals("0:1", sentRange.path("targetNodes").asString());
        assertEquals("busybox", sentRange.path("container").path("image").asString());
        assertEquals("echo", sentRange.path("container").path("command").get(0).asString());
        assertEquals("{\"consumableResourceList\":[{\"consumableResource\":\"seats\",\"quantity\":2}]}",
                sentRange.path("consumableResourceProperties").toString());
    }

    private StackResource updatedDefinitionResource(boolean skipDeregister, boolean declared) {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN + "-r2"));
        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        r.getAttributes().put("JobDefinitionName", "def");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "def");
        props.put("Type", "container");
        props.putObject("ContainerProperties").put("Image", "busybox");
        if (declared) {
            props.putObject("ResourceRetentionPolicy").put("SkipDeregisterOnUpdate", skipDeregister);
        }
        provisioner.provision(r, props, updateCtx(JD_ARN));
        return r;
    }

    /** SkipDeregisterOnUpdate is false by default, also where the template has no ResourceRetentionPolicy. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTemplateThatDoesNotSkipDeregisterOnUpdateDeregistersThePriorRevisionOnceTheUpdateCommits(boolean declared) {
        StackResource r = updatedDefinitionResource(false, declared);

        assertTrue(provisioner.hasReplacementUpdate(r), "the prior revision is owed a deregister");
        assertEquals(JD_ARN, provisioner.updateCleanupPhysicalId(r));
        verify(batch, never()).teardownJobDefinition(any());

        provisioner.completeUpdate(r);

        verify(batch).teardownJobDefinition(JD_ARN);
        verify(batch, never()).teardownJobDefinition(JD_ARN + "-r2");
    }

    @Test
    void aTemplateThatSkipsDeregisterOnUpdateKeepsThePriorRevision() {
        StackResource r = updatedDefinitionResource(true, true);

        assertFalse(provisioner.hasReplacementUpdate(r), "the prior revision stays active");
        provisioner.completeUpdate(r);
        verify(batch, never()).teardownJobDefinition(any());
    }

    @Test
    void rollingBackAnUpdateThatWouldHaveDeregisteredTheOldRevisionDeletesTheNewOneAndKeepsTheOld() {
        StackResource r = updatedDefinitionResource(false, true);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(batch).teardownJobDefinition(JD_ARN + "-r2");
        verify(batch, never()).teardownJobDefinition(JD_ARN);
        assertEquals(JD_ARN, r.getPhysicalId(), "the resource names the prior revision again");
    }

    // ── compute environment settings ─────────────────────────────────────────

    private ObjectNode environmentSettingsProps() {
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "envy");
        props.put("Type", "UNMANAGED");
        props.put("Context", "team-a");
        props.put("UnmanagedvCpus", 8);
        props.putObject("EcsSettings").put("ContainerInsights", "ENHANCED");
        ObjectNode eks = props.putObject("EksConfiguration");
        eks.put("EksClusterArn", "arn:aws:eks:us-east-1:000000000000:cluster/c1");
        eks.put("KubernetesNamespace", "batch");
        eks.putObject("AccessEntry").put("DesiredState", "ENABLED");
        props.putObject("UpdatePolicy").put("TerminateJobsOnUpdate", true).put("JobExecutionTimeoutMinutes", 60);
        return props;
    }

    private void assertEnvironmentSettings(JsonNode request) {
        assertEquals("team-a", request.path("context").asString());
        assertEquals(8, request.path("unmanagedvCpus").asInt());
        assertEquals("ENHANCED", request.path("ecsSettings").path("containerInsights").asString());
        JsonNode eks = request.path("eksConfiguration");
        assertEquals("arn:aws:eks:us-east-1:000000000000:cluster/c1", eks.path("eksClusterArn").asString());
        assertEquals("batch", eks.path("kubernetesNamespace").asString());
        assertEquals("ENABLED", eks.path("accessEntry").path("desiredState").asString());
    }

    private void assertEnvironmentUpdatePolicy(JsonNode request) {
        assertTrue(request.path("updatePolicy").path("terminateJobsOnUpdate").asBoolean());
        assertEquals(60, request.path("updatePolicy").path("jobExecutionTimeoutMinutes").asInt());
    }

    @Test
    void computeEnvironmentCreateCarriesItsContextCpusEcsSettingsAndEksConfiguration() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN));

        provisioner.provision(resource("AWS::Batch::ComputeEnvironment", "Compute"),
                environmentSettingsProps(), ctx());

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createComputeEnvironment(req.capture(), anyString());
        assertEnvironmentSettings(req.getValue());
        assertFalse(req.getValue().has("updatePolicy"), "CreateComputeEnvironment has no update policy");
    }

    @Test
    void computeEnvironmentCreateSetsItsUpdatePolicyWithAnUpdateStraightAfter() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN));

        provisioner.provision(resource("AWS::Batch::ComputeEnvironment", "Compute"),
                environmentSettingsProps(), ctx());

        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).updateComputeEnvironment(update.capture());
        assertEquals(CE_ARN, update.getValue().path("computeEnvironment").asString());
        assertEnvironmentUpdatePolicy(update.getValue());
    }

    @Test
    void aComputeEnvironmentWhoseUpdatePolicyIsRefusedIsTornDownAgain() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN));
        when(batch.updateComputeEnvironment(any()))
                .thenThrow(new AwsException("ClientException", "refused", 400));

        assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::Batch::ComputeEnvironment", "Compute"), environmentSettingsProps(), ctx()));

        verify(batch).teardownComputeEnvironment(CE_ARN);
    }

    @Test
    void computeEnvironmentSendsNoneOfTheSettingsTheTemplateDoesNotDeclare() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN));
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "envy");
        props.put("Type", "MANAGED");

        provisioner.provision(resource("AWS::Batch::ComputeEnvironment", "Compute"), props, ctx());

        ArgumentCaptor<JsonNode> req = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createComputeEnvironment(req.capture(), anyString());
        for (String member : new String[] {"context", "unmanagedvCpus", "ecsSettings", "eksConfiguration",
            "updatePolicy"}) {
            assertFalse(req.getValue().has(member), member);
        }
        verify(batch, never()).updateComputeEnvironment(any());
    }

    @Test
    void updatingAComputeEnvironmentCarriesTheSettingsInPlace() {
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");

        provisioner.provision(r, environmentSettingsProps(), updateCtx(CE_ARN));

        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).updateComputeEnvironment(update.capture());
        verify(batch, never()).createComputeEnvironment(any(), anyString());
        assertEquals(CE_ARN, update.getValue().path("computeEnvironment").asString());
        assertEnvironmentSettings(update.getValue());
        assertEnvironmentUpdatePolicy(update.getValue());
    }

    @Test
    void rollingBackAComputeEnvironmentUpdateRestoresTheSettingsItFound() {
        ObjectNode described = mapper.createObjectNode();
        ObjectNode before = described.putArray("computeEnvironments").addObject();
        before.put("arn", CE_ARN).put("state", "ENABLED").put("context", "team-before").put("unmanagedvCpus", 2);
        before.putObject("ecsSettings").put("containerInsights", "DISABLED");
        before.putObject("updatePolicy").put("terminateJobsOnUpdate", false).put("jobExecutionTimeoutMinutes", 30);
        when(batch.describeComputeEnvironments(any())).thenReturn(described);
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        provisioner.provision(r, environmentSettingsProps(), updateCtx(CE_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        JsonNode restore = restored();
        assertEquals("team-before", restore.path("context").asString());
        assertEquals(2, restore.path("unmanagedvCpus").asInt());
        assertEquals("DISABLED", restore.path("ecsSettings").path("containerInsights").asString());
        assertFalse(restore.path("updatePolicy").path("terminateJobsOnUpdate").asBoolean());
        assertEquals(30, restore.path("updatePolicy").path("jobExecutionTimeoutMinutes").asInt());
    }

    // ── required properties ──────────────────────────────────────────────────

    @Test
    void aJobQueueWithoutPriorityIsRejected() {
        // Priority is the schema's only required property for this type. The switch substituted 1,
        // so a template missing it applied cleanly here and failed on AWS.
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");

        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::Batch::JobQueue", "Queue"), props, ctx()));

        assertEquals("ValidationError", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("Priority"));
        verify(batch, never()).createJobQueue(any(), anyString());
    }

    @Test
    void aComputeEnvironmentWithoutTypeIsRejected() {
        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::Batch::ComputeEnvironment", "Compute"),
                mapper.createObjectNode().put("ComputeEnvironmentName", "envy"), ctx()));

        assertEquals("ValidationError", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("Type"));
    }

    @Test
    void aJobDefinitionWithoutTypeIsRejected() {
        // The switch defaulted this to "container"; the schema makes it required.
        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::Batch::JobDefinition", "Definition"),
                mapper.createObjectNode().put("JobDefinitionName", "def"), ctx()));

        assertEquals("ValidationError", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("Type"));
    }

    @Test
    void aJobDefinitionDoesNotAdvertiseARevisionAttribute() {
        // Revision is not a property of AWS::Batch::JobDefinition in the registry schema and the
        // legacy spec gives the type no attributes either, so Fn::GetAtt on it fails on AWS.
        // Offering it here would let a template pass on floci and break on AWS.
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN).put("revision", 1));
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "def");
        props.put("Type", "container");
        props.putObject("ContainerProperties").put("Image", "busybox");

        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        provisioner.provision(r, props, ctx());

        assertFalse(r.getAttributes().containsKey("Revision"));
        assertEquals(JD_ARN, r.getAttributes().get("JobDefinitionArn"));
    }

    // ── delete ───────────────────────────────────────────────────────────────

    @Test
    void deletingTearsEachTypeDownThroughTheServiceInOneStep() {
        // The disable-before-delete order and the already-gone guard live in BatchService's
        // teardown methods, under one hold of its lock (BatchServiceTest pins them); the
        // provisioner must not re-implement them as separately locked calls.
        provisioner.delete("AWS::Batch::ComputeEnvironment", CE_ARN, "us-east-1");
        provisioner.delete("AWS::Batch::JobQueue", JQ_ARN, "us-east-1");
        provisioner.delete("AWS::Batch::JobDefinition", JD_ARN, "us-east-1");

        verify(batch).teardownComputeEnvironment(CE_ARN);
        verify(batch).teardownJobQueue(JQ_ARN);
        verify(batch).teardownJobDefinition(JD_ARN);
        verify(batch, never()).describeComputeEnvironments(any());
        verify(batch, never()).updateComputeEnvironment(any());
        verify(batch, never()).deleteComputeEnvironment(any());
        verify(batch, never()).updateJobQueue(any());
        verify(batch, never()).deleteJobQueue(any());
        verify(batch, never()).deregisterJobDefinition(any());
    }

    @Test
    void aRefusedDeletePropagatesInsteadOfBeingSwallowed() {
        // The failure that must not be tolerated: a compute environment still attached to a queue.
        // Swallowing it would report a green stack delete over a resource that is still there.
        when(batch.teardownComputeEnvironment(CE_ARN)).thenThrow(new AwsException("ClientException",
                "Cannot delete compute environment still associated with a job queue: envy", 400));

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Batch::ComputeEnvironment", CE_ARN, "us-east-1"));
        assertTrue(thrown.getMessage().contains("still associated with a job queue"));
    }

    @Test
    void deleteWithoutAPhysicalIdTouchesNothing() {
        provisioner.delete("AWS::Batch::JobQueue", null, "us-east-1");
        provisioner.delete("AWS::Batch::JobQueue", "", "us-east-1");

        verify(batch, never()).teardownJobQueue(any());
    }

    // ── replacement cleanup ──────────────────────────────────────────────────

    private ObjectNode detail(String key, String arn, Map<String, Object> fields) {
        ObjectNode out = mapper.createObjectNode();
        ObjectNode item = out.putArray(key).addObject();
        item.put("arn", arn);
        fields.forEach((k, v) -> {
            if (v instanceof Integer i) {
                item.put(k, i);
            } else {
                item.put(k, String.valueOf(v));
            }
        });
        return out;
    }

    @Test
    void renamingAComputeEnvironmentRecordsTheDisplacedOneForCleanup() {
        // The leak this closes: the rename created the replacement, but the engine was never told
        // a replacement happened, so the old environment stayed live in Batch forever.
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN + "-new"));
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "renamed");
        props.put("Type", "MANAGED");

        provisioner.provision(r, props, updateCtx(CE_ARN));

        assertTrue(provisioner.hasReplacementUpdate(r), "the engine has to learn a replacement happened");
        assertEquals(CE_ARN, provisioner.updateCleanupPhysicalId(r), "the displaced environment is owed a delete");
    }

    @Test
    void completingTheUpdateDeletesTheDisplacedComputeEnvironment() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN + "-new"));
        when(batch.describeComputeEnvironments(any()))
                .thenReturn(describeWith("computeEnvironments", CE_ARN));
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "renamed");
        props.put("Type", "MANAGED");
        provisioner.provision(r, props, updateCtx(CE_ARN));

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.applicable());
        assertTrue(result.complete(), "the displaced environment was deleted");
        verify(batch).teardownComputeEnvironment(CE_ARN);
    }

    /** The tags of a compute environment are create-only, so a new one takes its place under another name. */
    @Test
    void newTagsReplaceAComputeEnvironmentThatCloudFormationNamed() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN + "-new"));
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");

        provisioner.provision(r, taggedEnvironment(null, "blue"), updateCtx(CE_ARN, taggedEnvironment(null, "red")));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createComputeEnvironment(request.capture(), anyString());
        assertNotEquals("envy", JsonNodes.asText(request.getValue().path("computeEnvironmentName")));
        assertEquals("blue", JsonNodes.asText(request.getValue().path("tags").path("team")));
        verify(batch, never()).updateComputeEnvironment(any());
        assertEquals(CE_ARN, provisioner.updateCleanupPhysicalId(r), "the displaced environment is owed a delete");
    }

    @Test
    void newTagsAreRefusedForAComputeEnvironmentThatKeepsItsOwnName() {
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ProvisionContext ctx = updateCtx(CE_ARN, taggedEnvironment("envy", "red"));

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, taggedEnvironment("envy", "blue"), ctx));

        assertTrue(refused.getMessage().contains("custom-named resource requires replacing"), refused.getMessage());
        verify(batch, never()).createComputeEnvironment(any(), anyString());
        verify(batch, never()).updateComputeEnvironment(any());
    }

    /** A template's {@code ComputeResources} reach the service under the API's names and in the schema's types. */
    @Test
    void theComputeResourcesAreSentAsTheApiNamesThem() {
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN));

        provisioner.provision(resource("AWS::Batch::ComputeEnvironment", "Compute"), environment(null, null, """
                {"Type": "EC2", "MinvCpus": "0", "MaxvCpus": "4", "Subnets": ["subnet-a"], "InstanceTypes": ["m5"],
                 "InstanceRole": "batch", "UpdateToLatestImageVersion": "true", "Ec2KeyPair": "key",
                 "LaunchTemplate": {"LaunchTemplateId": "lt-1", "Overrides": [{"TargetInstanceTypes": ["m5.large"]}]},
                 "Ec2Configuration": [{"ImageType": "ECS_AL2023"}], "ScalingPolicy": {"MinScaleDownDelayMinutes": 20},
                 "Tags": {"Team": "Red"}, "CapacityTags": {"Cost": "Blue"}}"""), ctx());

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).createComputeEnvironment(request.capture(), anyString());
        assertEquals(mapper.readTree("""
                {"type": "EC2", "minvCpus": 0, "maxvCpus": 4, "subnets": ["subnet-a"], "instanceTypes": ["m5"],
                 "instanceRole": "batch", "updateToLatestImageVersion": true, "ec2KeyPair": "key",
                 "launchTemplate": {"launchTemplateId": "lt-1", "overrides": [{"targetInstanceTypes": ["m5.large"]}]},
                 "ec2Configuration": [{"imageType": "ECS_AL2023"}], "scalingPolicy": {"minScaleDownDelayMinutes": 20},
                 "tags": {"Team": "Red"}, "capacityTags": {"Cost": "Blue"}}"""),
                request.getValue().path("computeResources"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            "AllocationStrategy": "BEST_FIT_PROGRESSIVE"               | "AllocationStrategy": "SPOT_CAPACITY_OPTIMIZED"
            "BidPercentage": 50                                        | "BidPercentage": 60
            "Ec2Configuration": [{"ImageType": "ECS_AL2"}]             | "Ec2Configuration": [{"ImageType": "EKS_AL2"}]
            "Ec2KeyPair": "a"                                          | "Ec2KeyPair": "b"
            "ImageId": "ami-1"                                         | "ImageId": "ami-2"
            "InstanceRole": "a"                                        | "InstanceRole": "b"
            "InstanceTypes": ["m5"]                                    | "InstanceTypes": ["m5", "c5"]
            "LaunchTemplate": {"LaunchTemplateId": "lt-1"}             | "LaunchTemplate": {"LaunchTemplateId": "lt-2"}
            "PlacementGroup": "a"                                      | "MaxvCpus": 4
            "SecurityGroupIds": ["sg-1"]                               | "SecurityGroupIds": ["sg-2"]
            "Subnets": ["subnet-1"]                                    | "Subnets": ["subnet-2"]
            "MaxvCpus": 4                                              | "Tags": {"team": "a"}
            "Type": "EC2"                                              | "Type": "SPOT"
            "UpdateToLatestImageVersion": false                        | "UpdateToLatestImageVersion": true
            """)
    void aChangeThatReplacesTheInstancesReplacesTheEnvironmentUnlessTheTemplateSaysNo(String before, String after) {
        String former = before.contains("\"Type\"") ? "{" + before + "}" : "{\"Type\": \"EC2\", " + before + "}";
        String next = after.contains("\"Type\"") ? "{" + after + "}" : "{\"Type\": \"EC2\", " + after + "}";

        assertTrue(replaces(former, next, null));
        assertTrue(replaces(former, next, "true"));
        assertFalse(replaces(former, next, "false"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"Type": "EC2", "MaxvCpus": 4}                      | {"Type": "EC2", "MaxvCpus": 8}
            {"Type": "EC2", "MaxvCpus": 4}                      | {"Type": "EC2", "MaxvCpus": "4"}
            {"Type": "EC2", "MinvCpus": 0}                      | {"Type": "EC2", "MinvCpus": 2}
            {"Type": "EC2", "DesiredvCpus": 0}                  | {"Type": "EC2", "DesiredvCpus": 2}
            {"Type": "EC2"}                                     | {"Type": "EC2", "CapacityTags": {"team": "a"}}
            {"Type": "EC2"}                                     | {"Type": "EC2", "UpdateToLatestImageVersion": false}
            {"Type": "FARGATE", "Subnets": ["subnet-1"]}        | {"Type": "FARGATE", "Subnets": ["subnet-2"]}
            {"Type": "FARGATE", "SecurityGroupIds": ["sg-1"]}   | {"Type": "FARGATE_SPOT", "SecurityGroupIds": ["sg-2"]}
            """)
    void aChangeThatReplacesNoInstancesIsMadeInPlace(String before, String after) {
        assertFalse(replaces(before, after, null));
    }

    /** "If you switch between EC2 and FARGATE, CloudFormation will create a new compute environment". */
    @ParameterizedTest
    @CsvSource({"EC2, FARGATE", "FARGATE_SPOT, SPOT"})
    void aSwitchBetweenInstancesAndFargateAlwaysReplacesTheEnvironment(String before, String after) {
        assertTrue(replaces("{\"Type\": \"" + before + "\"}", "{\"Type\": \"" + after + "\"}", "false"));
    }

    @Test
    void aReplacementIsRefusedForAnEnvironmentThatKeepsItsOwnName() {
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ProvisionContext ctx = updateCtx(CE_ARN, environment("envy", null, "{\"Type\": \"EC2\", \"ImageId\": \"a\"}"));

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r,
                environment("envy", null, "{\"Type\": \"EC2\", \"ImageId\": \"b\"}"), ctx));

        assertTrue(refused.getMessage().contains("custom-named resource requires replacing"), refused.getMessage());
        verify(batch, never()).createComputeEnvironment(any(), anyString());
        verify(batch, never()).updateComputeEnvironment(any());
    }

    /** Whether the update makes another environment, as nothing else than that or a change in place may happen. */
    private boolean replaces(String before, String after, String replace) {
        Mockito.reset(batch);
        when(batch.createComputeEnvironment(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("computeEnvironmentArn", CE_ARN + "-new"));
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ObjectNode prior = environment(null, null, before);
        ObjectNode props = environment(null, replace, after);

        provisioner.provision(r, props, updateCtx(CE_ARN, prior));

        boolean replaced = provisioner.hasReplacementUpdate(r);
        verify(batch, Mockito.times(replaced ? 1 : 0)).createComputeEnvironment(any(), anyString());
        verify(batch, Mockito.times(replaced ? 0 : 1)).updateComputeEnvironment(any());
        assertEquals(replaced ? CE_ARN + "-new" : CE_ARN, r.getPhysicalId());
        return replaced;
    }

    private ObjectNode environment(String name, String replace, String computeResources) {
        ObjectNode props = mapper.createObjectNode().put("Type", "MANAGED");
        if (name != null) {
            props.put("ComputeEnvironmentName", name);
        }
        if (replace != null) {
            props.put("ReplaceComputeEnvironment", replace);
        }
        props.set("ComputeResources", mapper.readTree(computeResources));
        return props;
    }

    private ObjectNode taggedEnvironment(String name, String team) {
        ObjectNode props = mapper.createObjectNode().put("Type", "UNMANAGED");
        if (name != null) {
            props.put("ComputeEnvironmentName", name);
        }
        props.putObject("Tags").put("team", team);
        return props;
    }

    @Test
    void anInPlaceUpdateOwesNoReplacementCleanup() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "9");

        provisioner.provision(r, props, updateCtx(JQ_ARN));

        assertFalse(provisioner.hasReplacementUpdate(r), "nothing was displaced");
    }

    @Test
    void aJobDefinitionRevisionBumpThatKeepsThePriorOneIsNotAReplacement() {
        // The schema's primaryIdentifier for this type is JobDefinitionName rather than the ARN. Recording the
        // bump as a replacement would have the cleanup deregister the revision that the template keeps.
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN + "-r2"));
        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        r.getAttributes().put("JobDefinitionName", "my-stack-Definition-ab12cd");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "my-stack-Definition-ab12cd");
        props.put("Type", "container");
        props.putObject("ResourceRetentionPolicy").put("SkipDeregisterOnUpdate", true);

        provisioner.provision(r, props, updateCtx(JD_ARN));

        assertFalse(provisioner.hasReplacementUpdate(r),
                "a new revision under the same name replaces nothing");
    }

    @Test
    void renamingAJobDefinitionIsAReplacement() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN + "-renamed"));
        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        r.getAttributes().put("JobDefinitionName", "my-stack-Definition-ab12cd");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "renamed");
        props.put("Type", "container");

        provisioner.provision(r, props, updateCtx(JD_ARN));

        assertTrue(provisioner.hasReplacementUpdate(r), "a changed name replaces the definition");
        assertEquals(JD_ARN, provisioner.updateCleanupPhysicalId(r));
    }

    // ── update rollback ──────────────────────────────────────────────────────

    @Test
    void rollingBackAnInPlaceComputeEnvironmentUpdateRestoresWhatItFound() {
        // Without this the resource fell to "Rollback is not implemented", which drives the whole
        // stack to UPDATE_ROLLBACK_FAILED and leaves the environment on the failed update's values.
        when(batch.describeComputeEnvironments(any())).thenReturn(
                detail("computeEnvironments", CE_ARN,
                        Map.of("state", "ENABLED", "serviceRole", "role-before")));
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "envy");
        props.put("Type", "MANAGED");
        props.put("State", "DISABLED");
        props.put("ServiceRole", "role-after");
        provisioner.provision(r, props, updateCtx(CE_ARN));

        assertTrue(provisioner.rollbackUpdate(r), "an in-place update is restorable from the snapshot");

        JsonNode restore = restored();
        assertEquals("ENABLED", restore.path("state").asString(), "the state it was found with");
        assertEquals("role-before", restore.path("serviceRole").asString());
    }

    /** UpdateComputeEnvironment keeps what it is not sent, so the undo does not go through it. */
    @Test
    void aRollbackTakesAwayAValueTheFailedUpdateAdded() {
        when(batch.describeComputeEnvironments(any())).thenReturn(
                detail("computeEnvironments", CE_ARN, Map.of("state", "ENABLED")));
        StackResource r = resource("AWS::Batch::ComputeEnvironment", "Compute");
        r.getAttributes().put("ComputeEnvironmentName", "envy");
        ObjectNode props = mapper.createObjectNode();
        props.put("ComputeEnvironmentName", "envy");
        props.put("Type", "MANAGED");
        props.put("ServiceRole", "role-the-update-added");
        provisioner.provision(r, props, updateCtx(CE_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        assertFalse(restored().has("serviceRole"));
        verify(batch).updateComputeEnvironment(any());
    }

    private JsonNode restored() {
        ArgumentCaptor<JsonNode> before = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch).restoreComputeEnvironment(eq(CE_ARN), before.capture());
        return before.getValue();
    }

    @Test
    void rollingBackAnInPlaceJobQueueUpdateRestoresPriorityAndState() {
        when(batch.describeJobQueues(any())).thenReturn(
                detail("jobQueues", JQ_ARN, Map.of("state", "ENABLED", "priority", 3)));
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "9");
        props.put("State", "DISABLED");
        provisioner.provision(r, props, updateCtx(JQ_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<JsonNode> calls = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch, Mockito.times(2)).updateJobQueue(calls.capture());
        JsonNode restore = calls.getAllValues().get(1);
        assertEquals(3, restore.path("priority").asInt(), "the priority it was found with");
        assertEquals("ENABLED", restore.path("state").asString());
    }

    @Test
    void rollingBackAJobQueueUpdateRestoresTheSettingsItFoundAndClearsWhatItAdded() {
        // The queue had a scheduling policy and a service environment order but no time limit
        // actions: describe leaves the empty list out, and the failed update added one.
        ObjectNode described = detail("jobQueues", JQ_ARN,
                Map.of("state", "ENABLED", "priority", 3, "schedulingPolicyArn", SP_ARN));
        ((ObjectNode) described.path("jobQueues").get(0)).putArray("serviceEnvironmentOrder").addObject()
                .put("order", 1).put("serviceEnvironment", "se-before");
        when(batch.describeJobQueues(any())).thenReturn(described);
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        provisioner.provision(r, queueSettingsProps(), updateCtx(JQ_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<JsonNode> calls = ArgumentCaptor.forClass(JsonNode.class);
        verify(batch, Mockito.times(2)).updateJobQueue(calls.capture());
        JsonNode restore = calls.getAllValues().get(1);
        assertEquals(SP_ARN, restore.path("schedulingPolicyArn").asString());
        assertEquals("se-before",
                restore.path("serviceEnvironmentOrder").get(0).path("serviceEnvironment").asString());
        assertTrue(restore.path("jobStateTimeLimitActions").isArray(), "the added list is replaced");
        assertEquals(0, restore.path("jobStateTimeLimitActions").size());
    }

    @Test
    void rollingBackAJobDefinitionRevisionDeregistersTheOneTheUpdateRegistered() {
        when(batch.registerJobDefinition(any(), anyString()))
                .thenReturn(mapper.createObjectNode().put("jobDefinitionArn", JD_ARN + "-r2"));
        when(batch.describeJobDefinitions(any()))
                .thenReturn(describeWith("jobDefinitions", JD_ARN + "-r2"));
        StackResource r = resource("AWS::Batch::JobDefinition", "Definition");
        r.getAttributes().put("JobDefinitionName", "my-stack-Definition-ab12cd");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobDefinitionName", "my-stack-Definition-ab12cd");
        props.put("Type", "container");
        props.putObject("ResourceRetentionPolicy").put("SkipDeregisterOnUpdate", true);
        provisioner.provision(r, props, updateCtx(JD_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(batch).teardownJobDefinition(JD_ARN + "-r2");
        verify(batch, never()).teardownJobDefinition(JD_ARN);
        assertEquals(JD_ARN, r.getPhysicalId(), "the resource names the prior revision again");
    }

    @Test
    void aResourceThisUpdateNeverTouchedReportsItCannotBeRolledBack() {
        // Answering true here would claim a restore that never happened. False is the honest
        // answer and is what makes the engine report the resource accurately.
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");

        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void clearingTheUpdateDropsTheSnapshot() {
        when(batch.describeJobQueues(any())).thenReturn(
                detail("jobQueues", JQ_ARN, Map.of("state", "ENABLED", "priority", 3)));
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "9");
        provisioner.provision(r, props, updateCtx(JQ_ARN));

        provisioner.clearUpdate(r);
        // The engine drops the record of the tags with what the undo of the update needs.
        r.getAttributes().remove(MovedTags.SNAPSHOT_ATTR);

        assertFalse(r.getAttributes().containsKey(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(r), "a spent snapshot cannot be replayed");
    }

    // ── Priority validation ──────────────────────────────────────────────────

    @Test
    void aNonNumericPriorityFailsValidationInsteadOfThrowingNumberFormatException() {
        // It used to reach Integer.parseInt unguarded and escape as a 500 rather than the failed
        // validation it is.
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "high");

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", thrown.getErrorCode());
        assertEquals(400, thrown.getHttpStatus());
        assertTrue(thrown.getMessage().contains("must be an integer"));
        verify(batch, never()).createJobQueue(any(), anyString());
    }

    @Test
    void anOutOfRangePriorityFailsValidation() {
        // The registry schema types Priority as integer, minimum 0, maximum 1000.
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "1001");

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("between 0 and 1000"));
        verify(batch, never()).createJobQueue(any(), anyString());
    }

    @Test
    void aNonNumericPriorityIsRejectedOnTheUpdatePathToo() {
        StackResource r = resource("AWS::Batch::JobQueue", "Queue");
        r.getAttributes().put("JobQueueName", "queue");
        ObjectNode props = mapper.createObjectNode();
        props.put("JobQueueName", "queue");
        props.put("Priority", "high");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, updateCtx(JQ_ARN)));

        verify(batch, never()).updateJobQueue(any());
    }
}
