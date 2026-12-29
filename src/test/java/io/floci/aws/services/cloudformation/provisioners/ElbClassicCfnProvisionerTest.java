package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elb.model.ClassicHealthCheck;
import io.floci.aws.services.elb.model.ClassicListener;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ElbClassicCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final ElbClassicService service = mock(ElbClassicService.class);
    private final ElbClassicCfnProvisioner provisioner = new ElbClassicCfnProvisioner(service);
    private final StackResource resource = new StackResource();
    private final ClassicLoadBalancer loadBalancer = new ClassicLoadBalancer();

    @BeforeEach
    void setup() {
        resource.setLogicalId("Web");
        resource.setResourceType("AWS::ElasticLoadBalancing::LoadBalancer");
        loadBalancer.setLoadBalancerName("web");
        loadBalancer.setScheme("internet-facing");
        loadBalancer.setDnsName("web.example.test");
        loadBalancer.setCanonicalHostedZoneName("web.example.test");
        loadBalancer.setCanonicalHostedZoneNameId("test-zone");
        loadBalancer.setHealthCheck(ClassicHealthCheck.defaults());
        ClassicListener listener = new ClassicListener();
        listener.setProtocol("HTTP");
        listener.setLoadBalancerPort(80);
        listener.setInstancePort(8080);
        loadBalancer.setListeners(List.of(listener));
        when(service.requireLoadBalancer(REGION, "web")).thenReturn(loadBalancer);
        when(service.createLoadBalancer(eq(REGION), eq("web"), anyList(), anyList(),
                anyList(), anyList(), anyString(), anyMap())).thenReturn(loadBalancer);
    }

    // Catches: nodes that start anew for each setting of a new load balancer.
    @Test
    void theNodesStartOnceWithAllSettingsOfTheTemplate() {
        provisioner.provision(resource, properties(), context(null, null));

        InOrder calls = inOrder(service);
        calls.verify(service).holdNodes(REGION, "web");
        calls.verify(service).createLoadBalancer(eq(REGION), eq("web"), anyList(), anyList(), anyList(), anyList(),
                anyString(), anyMap());
        calls.verify(service).modifyLoadBalancerAttributes(eq(REGION), eq("web"), any());
        calls.verify(service).startNodes(REGION, "web");
        verify(service, times(1)).startNodes(anyString(), anyString());
    }

    @Test
    void aFailureLeavesNoNodesHeld() {
        doThrow(new AwsException("ValidationError", "bad attributes", 400))
                .when(service).modifyLoadBalancerAttributes(eq(REGION), eq("web"), any());

        assertThrows(AwsException.class, () -> provisioner.provision(resource, properties(), context(null, null)));

        verify(service, never()).startNodes(anyString(), anyString());
        verify(service).releaseNodes(REGION, "web");
    }

    @Test
    void failedCreateCompensatesOnlyItsNewLoadBalancer() {
        RuntimeException failure = new AwsException("ValidationError", "bad attributes", 400);
        doThrow(failure).when(service).modifyLoadBalancerAttributes(eq(REGION), eq("web"), any());

        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties(), context(null, null))));

        verify(service).deleteLoadBalancer(REGION, "web");
        verify(service, never()).restoreLoadBalancerConfiguration(anyString(), anyString(), any());
        assertFalse(resource.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void aReplacementThatCannotBeDeletedIsLeftToTheNextCleanup() {
        RuntimeException failure = new AwsException("ValidationError", "bad attributes", 400);
        RuntimeException cleanup = new AwsException("InternalFailure", "cleanup refused", 500);
        resource.setPhysicalId("old");
        doThrow(failure).when(service).modifyLoadBalancerAttributes(eq(REGION), eq("web"), any());
        doThrow(cleanup).doNothing().when(service).deleteLoadBalancer(REGION, "web");

        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties(), context("old", properties()))));

        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
        // The rollback is not to delete it, nor to fail for it: the resource is the old load balancer again.
        assertNull(resource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertNull(resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        StackResource restored = new StackResource();
        restored.setLogicalId("Web");
        restored.setResourceType("AWS::ElasticLoadBalancing::LoadBalancer");
        restored.setPhysicalId("old");
        ReplacementCleanup.mergeDisplaced(restored, resource);
        assertTrue(provisioner.completeUpdate(restored).complete());
        verify(service, times(2)).deleteLoadBalancer(REGION, "web");
        verify(service, never()).deleteLoadBalancer(REGION, "old");
    }

    // Catches: an update with rollback disabled whose replacement was deleted again. The next one took the load
    // balancer for one that has the properties of the failed update, and could replace it without a need.
    @Test
    void aReplacementThatFailedAndIsGoneLeavesTheFormerLoadBalancerAsItWas() {
        when(service.hasLoadBalancer(REGION, "old")).thenReturn(true);
        when(service.requireLoadBalancer(REGION, "old")).thenReturn(loadBalancer);
        resource.setPhysicalId("old");
        doThrow(new AwsException("ValidationError", "bad attributes", 400))
                .when(service).modifyLoadBalancerAttributes(eq(REGION), eq("web"), any());

        assertThrows(AwsException.class, () -> provisioner.provision(resource, properties(),
                context("old", properties().put("LoadBalancerName", "old"))));

        verify(service).deleteLoadBalancer(REGION, "web");
        assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
    }

    @Test
    void failedInPlaceUpdateRestoresSnapshotWithoutDeletingTheResource() {
        when(service.hasLoadBalancer(REGION, "web")).thenReturn(true);
        resource.setPhysicalId("web");
        RuntimeException failure = new AwsException("ValidationError", "bad attributes", 400);
        doThrow(failure).when(service).modifyLoadBalancerAttributes(eq(REGION), eq("web"), any());

        assertSame(failure, assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties(),
                        context("web", properties().put("CrossZone", true)))));

        verify(service).restoreLoadBalancerConfiguration(eq(REGION), eq("web"), argThat(previous ->
                previous.getHealthCheck().getTarget().equals(loadBalancer.getHealthCheck().getTarget())
                        && previous.getListeners().getFirst().getInstancePort() == 8080));
        verify(service, never()).deleteLoadBalancer(anyString(), anyString());
    }

    @Test
    void failedSnapshotRestoreIsRetainedAndCanBeRetried() {
        when(service.hasLoadBalancer(REGION, "web")).thenReturn(true);
        resource.setPhysicalId("web");
        doThrow(new AwsException("ValidationError", "bad attributes", 400))
                .when(service).modifyLoadBalancerAttributes(eq(REGION), eq("web"), any());
        doThrow(new AwsException("InternalFailure", "restore refused", 500)).doNothing()
                .when(service).restoreLoadBalancerConfiguration(eq(REGION), eq("web"), any());

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties(),
                        context("web", properties().put("CrossZone", true))));
        resource.setStatus("UPDATE_FAILED");
        assertTrue(provisioner.requiresUpdateRecovery(resource));
        assertTrue(provisioner.rollbackUpdate(resource));
        assertFalse(provisioner.requiresUpdateRecovery(resource));
    }

    @Test
    void duplicateNameDoesNotBecomeOwnedByTheFailedStack() {
        when(service.createLoadBalancer(eq(REGION), eq("web"), anyList(), anyList(),
                anyList(), anyList(), anyString(), anyMap()))
                .thenThrow(new AwsException("DuplicateLoadBalancerName", "already exists", 400));

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties(), context(null, null)));

        verify(service, never()).deleteLoadBalancer(anyString(), anyString());
        assertNull(resource.getPhysicalId());
    }

    @Test
    void unsupportedBackendPolicyFailsBeforeAllocation() {
        ObjectNode properties = properties();
        properties.putArray("Policies").addObject().put("PolicyName", "backend")
                .put("PolicyType", "ProxyProtocolPolicyType");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties, context(null, null)));

        assertEquals("UnsupportedOperation", failure.getErrorCode());
        verifyNoInteractions(service);
    }

    /** An Auto Scaling group registers its instances itself, and an update that writes everything leaves them. */
    @Test
    void instancesThatNoTemplateNamedAreNeitherTakenNorAskedFor() {
        when(service.hasLoadBalancer(REGION, "web")).thenReturn(true);
        loadBalancer.setInstanceIds(List.of("i-1"));
        resource.setPhysicalId("web");
        List<String> asked = new ArrayList<>();
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        when(access.enforces()).thenReturn(true);
        doAnswer(call -> asked.add(call.getArgument(0))).when(access).require(anyString(), any(), any());
        CfnHandlerWork work = new CfnHandlerWork(access, new CfnHandlerAccess(CfnResourceAccesses.unchecked()),
                provisioner, false);

        ObjectNode moved = properties();
        ((ObjectNode) moved.path("Listeners").get(0)).put("InstancePort", 9090);
        provisioner.provision(resource, moved, new ProvisionContext(context("web", null).engine(), REGION,
                "000000000000", "test-stack", "web", event -> { }, null, null, null, null, null, null,
                new CfnPassedRoles(null, false), work));

        assertEquals(List.of("elasticloadbalancing:CreateLoadBalancerListeners",
                "elasticloadbalancing:DeleteLoadBalancerListeners"), asked);
        verify(service, never()).deregisterInstances(anyString(), anyString(), anyList());
    }

    /** The request that makes listeners has those the load balancer lacks, and the one that undoes a delete its own. */
    @Test
    void onlyTheListenersThatMoveAreAskedFor() {
        when(service.hasLoadBalancer(REGION, "web")).thenReturn(true);
        loadBalancer.setListeners(List.of(listener("HTTP", 80), listener("TCP", 81)));
        resource.setPhysicalId("web");
        Map<String, JsonNode> asked = new LinkedHashMap<>();
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        when(access.enforces()).thenReturn(true);
        doAnswer(call -> asked.put(call.getArgument(0), call.getArgument(1))).when(access)
                .require(anyString(), any(), any());
        CfnHandlerWork work = new CfnHandlerWork(access, new CfnHandlerAccess(CfnResourceAccesses.unchecked()),
                provisioner, false);

        ObjectNode moved = properties();
        moved.withArray("Listeners").addObject().put("Protocol", "ssl").put("LoadBalancerPort", 443)
                .put("InstancePort", 8080);
        provisioner.provision(resource, moved, new ProvisionContext(context("web", null).engine(), REGION,
                "000000000000", "test-stack", "web", event -> { }, null, null, null, null, null, null,
                new CfnPassedRoles(null, false), work));

        assertEquals(List.of("ssl"), protocols(asked.get("elasticloadbalancing:CreateLoadBalancerListeners")));
        JsonNode undo = MAPPER.readTree(resource.getAttributes().get(CfnHandlerWork.CALLS_ATTR));
        assertEquals(List.of(List.of("TCP")), undo.valueStream()
                .filter(call -> "elasticloadbalancing:CreateLoadBalancerListeners"
                        .equals(call.path("operation").asString()))
                .map(call -> protocols(call.path("body"))).toList());
    }

    private static List<String> protocols(JsonNode request) {
        return request.path("Listeners").valueStream().map(value -> value.path("Protocol").asString()).toList();
    }

    private static ClassicListener listener(String protocol, int port) {
        ClassicListener listener = new ClassicListener();
        listener.setProtocol(protocol);
        listener.setLoadBalancerPort(port);
        listener.setInstancePort(8080);
        return listener;
    }

    private static ObjectNode properties() {
        ObjectNode properties = MAPPER.createObjectNode().put("LoadBalancerName", "web");
        properties.putArray("Listeners").addObject().put("Protocol", "HTTP")
                .put("LoadBalancerPort", 80).put("InstancePort", 8080);
        return properties;
    }

    private static ProvisionContext context(String prior, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(call -> {
            JsonNode node = call.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : node.asString();
        });
        when(engine.resolveNode(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveStringList(any())).thenCallRealMethod();
        return new ProvisionContext(engine, REGION, "000000000000", "test-stack", prior, event -> {}, priorProperties);
    }
}
