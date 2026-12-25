package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElbV2CfnLoadBalancerSourceNatTest {
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/web/12345678";
    private static final String SNAPSHOT = CfnRollback.LOAD_BALANCER_SOURCE_NAT_UPDATE_SNAPSHOT_ATTR;
    private final ElbV2Service service = mock(ElbV2Service.class);
    private final CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
    private final ElbV2CfnLoadBalancerSourceNat sourceNat = new ElbV2CfnLoadBalancerSourceNat(service);
    private final StackResource resource = new StackResource();
    private final AtomicReference<String> live = new AtomicReference<>();
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void setup() {
        resource.setLogicalId("Balancer");
        resource.setResourceType("AWS::ElasticLoadBalancingV2::LoadBalancer");
        resource.setPhysicalId(ARN);
        resource.setAttributes(new HashMap<>());
        when(engine.omitNoValue(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveNode(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolve(any())).thenAnswer(call -> ((JsonNode) call.getArgument(0)).asString());
        when(service.enablePrefixForIpv6SourceNat(REGION, ARN)).thenAnswer(call -> live.get());
        doAnswer(call -> {
            live.set(call.getArgument(2));
            return null;
        }).when(service).setEnablePrefixForIpv6SourceNat(eq(REGION), eq(ARN), anyString());
        doAnswer(call -> {
            live.set(call.getArgument(2));
            return null;
        }).when(service).restoreEnablePrefixForIpv6SourceNat(eq(REGION), eq(ARN), any());
    }

    @Test
    void anOmittedPropertyLeavesALoadBalancerThatNeverHadItUntouched() {
        sourceNat.apply(resource, null, context(true), false, () -> fail("Unexpected restore"));
        verify(service, never()).setEnablePrefixForIpv6SourceNat(anyString(), anyString(), anyString());
        assertNull(live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aDeclaredValueIsStoredOnCreateWithoutLeavingASnapshot() {
        sourceNat.apply(resource, "on", context(false), true, () -> fail("No prior load balancer"));
        assertEquals("on", live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateChangesTheValueAndItsRollbackPutsItBack() {
        live.set("off");
        sourceNat.apply(resource, "on", context(true), false, () -> fail("Unexpected restore"));
        assertEquals("on", live.get());
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        sourceNat.restore(resource);
        assertEquals("off", live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aRollbackBringsBackAnUnsetValueAsUnset() {
        sourceNat.apply(resource, "on", context(true), false, () -> fail("Unexpected restore"));
        assertEquals("on", live.get());
        sourceNat.restore(resource);
        assertNull(live.get());
    }

    @Test
    void aDroppedPropertyPutsALoadBalancerThatHasItOnBackToOff() {
        live.set("on");
        sourceNat.apply(resource, null, context(true), false, () -> fail("Unexpected restore"));
        assertEquals("off", live.get());
        sourceNat.restore(resource);
        assertEquals("on", live.get());
    }

    @Test
    void theSameValueIsNotWrittenAgain() {
        live.set("on");
        sourceNat.apply(resource, "on", context(true), false, () -> fail("Unexpected restore"));
        verify(service, never()).setEnablePrefixForIpv6SourceNat(anyString(), anyString(), anyString());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aLoadBalancerTheStackDidNotCreateOrKeepIsLeftAlone() {
        sourceNat.apply(resource, "on", context(false), false, () -> fail("Unexpected restore"));
        verify(service, never()).setEnablePrefixForIpv6SourceNat(anyString(), anyString(), anyString());
    }

    @Test
    void aRefusedValueRestoresTheEarlierStepsAndLeavesTheValue() {
        live.set("off");
        AwsException refusal = new AwsException("InvalidConfigurationRequest", "not dualstack", 400);
        doAnswer(call -> {
            throw refusal;
        }).when(service).setEnablePrefixForIpv6SourceNat(eq(REGION), eq(ARN), anyString());
        AtomicBoolean restoredEarlier = new AtomicBoolean();
        assertSame(refusal, assertThrows(AwsException.class, () -> sourceNat.apply(resource, "on", context(true),
                false, () -> restoredEarlier.set(true))));
        assertTrue(restoredEarlier.get());
        assertEquals("off", live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
        verify(service, never()).deleteLoadBalancer(anyString(), anyString());
    }

    @Test
    void aRefusedValueOnCreateRemovesTheNewLoadBalancer() {
        AwsException refusal = new AwsException("InvalidConfigurationRequest", "not dualstack", 400);
        doAnswer(call -> {
            throw refusal;
        }).when(service).setEnablePrefixForIpv6SourceNat(eq(REGION), eq(ARN), anyString());
        assertSame(refusal, assertThrows(AwsException.class, () -> sourceNat.apply(resource, "on", context(false),
                true, () -> fail("No prior load balancer"))));
        verify(service).deleteLoadBalancer(REGION, ARN);
    }

    @Test
    void aFailedFirstRestoreStillRunsTheEarlierRestore() {
        AwsException refusal = new AwsException("InvalidConfigurationRequest", "not dualstack", 400);
        AwsException restoreFailure = new AwsException("InternalFailure", "restore failed", 500);
        doAnswer(call -> {
            throw refusal;
        }).when(service).setEnablePrefixForIpv6SourceNat(eq(REGION), eq(ARN), anyString());
        doAnswer(call -> {
            throw restoreFailure;
        }).when(service).restoreEnablePrefixForIpv6SourceNat(eq(REGION), eq(ARN), any());
        AtomicBoolean restoredEarlier = new AtomicBoolean();
        assertSame(refusal, assertThrows(AwsException.class, () -> sourceNat.apply(resource, "on", context(true),
                false, () -> restoredEarlier.set(true))));
        assertTrue(restoredEarlier.get());
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        assertTrue(resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void theProvisionerAppliesTheValueOnAnUpdateAndItsRollbackRestoresIt() throws Exception {
        ElbV2CfnProvisioner provisioner = provisionerFindingTheBalancer();
        live.set("off");
        provisioner.provision(resource, mapper.readTree("""
                {"EnablePrefixForIpv6SourceNat":"on","IpAddressType":"dualstack"}
                """), context(true));
        assertEquals("on", live.get());
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("off", live.get());
        verify(service, never()).deleteLoadBalancer(anyString(), anyString());
    }

    @Test
    void theProvisionerPutsTheValueBackWhenTheAttributesAfterItAreRefused() throws Exception {
        ElbV2CfnProvisioner provisioner = provisionerFindingTheBalancer();
        live.set("off");
        AwsException refusal = new AwsException("ValidationError", "refused", 400);
        doAnswer(call -> {
            assertEquals("on", live.get());
            throw refusal;
        }).when(service).modifyLoadBalancerAttributes(eq(REGION), eq(ARN), anyMap());
        JsonNode props = mapper.readTree("""
                {"EnablePrefixForIpv6SourceNat":"on","IpAddressType":"dualstack",
                 "LoadBalancerAttributes":[{"Key":"deletion_protection.enabled","Value":"true"}]}
                """);
        assertSame(refusal, assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props, context(true))));
        assertEquals("off", live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void failedUpdateTrackingCarriesTheSnapshotForRetry() {
        resource.getAttributes().put(SNAPSHOT, "{\"previous\":\"off\"}");
        resource.setStatus("UPDATE_FAILED");
        ElbV2CfnProvisioner provisioner = new ElbV2CfnProvisioner(service, CfnResourceAccesses.unchecked());
        assertTrue(provisioner.requiresUpdateRecovery(resource));
        StackResource previous = new StackResource();
        previous.setAttributes(new HashMap<>());
        provisioner.mergeFailedUpdateResourceTracking(previous, resource);
        assertEquals(resource.getAttributes(), previous.getAttributes());
    }

    private ElbV2CfnProvisioner provisionerFindingTheBalancer() {
        LoadBalancer existing = new LoadBalancer();
        existing.setLoadBalancerArn(ARN);
        existing.setLoadBalancerName("web");
        existing.setAvailabilityZones(List.of());
        when(service.createLoadBalancer(eq(REGION), anyString(), isNull(), isNull(), eq("dualstack"),
                anyList(), anyList(), anyMap(), anyMap())).thenReturn(existing);
        return new ElbV2CfnProvisioner(service, CfnResourceAccesses.unchecked());
    }

    private ProvisionContext context(boolean update) {
        return new ProvisionContext(engine, REGION, "000000000000", "stack", update ? ARN : null);
    }
}
