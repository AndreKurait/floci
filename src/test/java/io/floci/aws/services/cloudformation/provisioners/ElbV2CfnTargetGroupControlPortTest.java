package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElbV2CfnTargetGroupControlPortTest {
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/12345678";
    private static final String SNAPSHOT = CfnRollback.TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR;
    private final ElbV2Service service = mock(ElbV2Service.class);
    private final CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
    private final ElbV2CfnTargetGroupControlPort controlPort = new ElbV2CfnTargetGroupControlPort(service);
    private final StackResource resource = new StackResource();
    private final AtomicReference<Integer> live = new AtomicReference<>();

    @BeforeEach
    void setup() {
        resource.setLogicalId("Group");
        resource.setResourceType("AWS::ElasticLoadBalancingV2::TargetGroup");
        resource.setPhysicalId(ARN);
        resource.setAttributes(new HashMap<>());
        when(service.targetControlPort(REGION, ARN)).thenAnswer(call -> live.get());
        doAnswer(call -> {
            live.set(call.getArgument(2));
            return null;
        }).when(service).setTargetControlPort(eq(REGION), eq(ARN), anyInt());
        doAnswer(call -> {
            live.set(call.getArgument(2));
            return null;
        }).when(service).restoreTargetControlPort(eq(REGION), eq(ARN), any());
    }

    @Test
    void anOmittedPropertyLeavesTheStoredPortAlone() {
        live.set(8000);
        controlPort.apply(resource, null, context(true), false);
        verify(service, never()).setTargetControlPort(anyString(), anyString(), anyInt());
        assertEquals(8000, live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aDeclaredPortIsStoredOnCreateWithoutLeavingASnapshot() {
        controlPort.apply(resource, 8081, context(false), true);
        assertEquals(8081, live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateChangesThePortAndItsRollbackPutsItBack() {
        live.set(8000);
        controlPort.apply(resource, 9000, context(true), false);
        assertEquals(9000, live.get());
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        controlPort.restore(resource);
        assertEquals(8000, live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aRollbackBringsBackAnUnsetPortAsUnset() {
        controlPort.apply(resource, 9000, context(true), false);
        assertEquals(9000, live.get());
        controlPort.restore(resource);
        assertNull(live.get());
    }

    @Test
    void theSamePortIsNotWrittenAgain() {
        live.set(9000);
        controlPort.apply(resource, 9000, context(true), false);
        verify(service, never()).setTargetControlPort(anyString(), anyString(), anyInt());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aTargetGroupTheStackDidNotCreateOrKeepIsLeftAlone() {
        live.set(8000);
        controlPort.apply(resource, 9000, context(false), false);
        verify(service, never()).setTargetControlPort(anyString(), anyString(), anyInt());
        assertEquals(8000, live.get());
    }

    @Test
    void aRefusedPortOnUpdateKeepsTheStoredPortAndLeavesNoSnapshot() {
        live.set(8000);
        AwsException refusal = new AwsException("ValidationError", "out of range", 400);
        doAnswer(call -> {
            throw refusal;
        }).when(service).setTargetControlPort(eq(REGION), eq(ARN), anyInt());
        assertSame(refusal, assertThrows(AwsException.class,
                () -> controlPort.apply(resource, 70000, context(true), false)));
        assertEquals(8000, live.get());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
        verify(service, never()).deleteTargetGroup(anyString(), anyString());
    }

    @Test
    void aRefusedPortOnCreateRemovesTheNewTargetGroup() {
        AwsException refusal = new AwsException("ValidationError", "out of range", 400);
        doAnswer(call -> {
            throw refusal;
        }).when(service).setTargetControlPort(eq(REGION), eq(ARN), anyInt());
        assertSame(refusal, assertThrows(AwsException.class,
                () -> controlPort.apply(resource, 70000, context(false), true)));
        verify(service).deleteTargetGroup(REGION, ARN);
    }

    @Test
    void aFailedRestoreKeepsTheSnapshotAndMarksTheRollbackFailure() {
        live.set(8000);
        AwsException refusal = new AwsException("ValidationError", "out of range", 400);
        doAnswer(call -> {
            throw refusal;
        }).when(service).setTargetControlPort(eq(REGION), eq(ARN), anyInt());
        doAnswer(call -> {
            throw new AwsException("InternalFailure", "restore failed", 500);
        }).when(service).restoreTargetControlPort(eq(REGION), eq(ARN), any());
        assertSame(refusal, assertThrows(AwsException.class,
                () -> controlPort.apply(resource, 70000, context(true), false)));
        assertTrue(resource.getAttributes().containsKey(SNAPSHOT));
        assertTrue(resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    private ProvisionContext context(boolean update) {
        return new ProvisionContext(engine, REGION, "000000000000", "stack", update ? ARN : null);
    }
}
