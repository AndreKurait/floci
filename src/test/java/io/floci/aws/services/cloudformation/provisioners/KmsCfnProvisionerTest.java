package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The key update snapshot in isolation: one mocked KMS service. What an update changed is kept until the stack
 * commits, and an undo that failed is kept for a ContinueUpdateRollback to try again.
 */
class KmsCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private static final String KEY_ID = "key";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final KmsService kms = mock(KmsService.class);
    private final KmsCfnProvisioner provisioner = new KmsCfnProvisioner(kms);

    private static KmsKey key(String description) {
        KmsKey key = new KmsKey();
        key.setKeyId(KEY_ID);
        key.setDescription(description);
        return key;
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Key");
        resource.setResourceType("AWS::KMS::Key");
        resource.setPhysicalId(KEY_ID);
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    private static ProvisionContext update() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "stack", KEY_ID);
    }

    @Test
    void anUnfinishedUpdateRetainsItsSnapshotUntilTheStackCommits() {
        when(kms.describeKey(KEY_ID, REGION)).thenReturn(key("before"));
        StackResource resource = resource();

        provisioner.provision(resource, mapper.createObjectNode().put("Description", "after"), update());

        assertNotNull(resource.getAttributes().get(CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR));
        verify(kms).updateKeyDescription(KEY_ID, "after", REGION);

        provisioner.completeUpdate(resource);

        assertNull(resource.getAttributes().get(CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(resource), "a committed update has nothing to roll back");
        verify(kms, never()).updateKeyDescription(KEY_ID, "before", REGION);
    }

    @Test
    void aRollbackRestoresTheSettingsTheUpdateChangedAndSpendsTheSnapshot() {
        KmsKey drifted = key("after");
        when(kms.describeKey(KEY_ID, REGION)).thenReturn(key("before"), drifted);
        StackResource resource = resource();
        provisioner.provision(resource, mapper.createObjectNode().put("Description", "after"), update());

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(kms).updateKeyDescription(KEY_ID, "before", REGION);
        assertNull(resource.getAttributes().get(CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aRollbackRestoresTheRotationPeriodAndThePendingWindow() {
        KmsKey before = rotated(100);
        when(kms.describeKey(KEY_ID, REGION)).thenReturn(before, rotated(200));
        StackResource resource = resource();
        provisioner.provision(resource, mapper.createObjectNode().put("EnableKeyRotation", true)
                .put("RotationPeriodInDays", 200).put("PendingWindowInDays", 9), update());
        verify(kms).enableKeyRotation(KEY_ID, 200, REGION);

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(kms).enableKeyRotation(KEY_ID, 100, REGION);
        provisioner.delete(resource, REGION);
        verify(kms).scheduleKeyDeletion(KEY_ID, 30, REGION);
    }

    @Test
    void aRemovedKeyWaitsForTheWindowOfTheTemplate() {
        when(kms.describeKey(KEY_ID, REGION)).thenReturn(rotated(100));
        StackResource resource = resource();
        provisioner.provision(resource, mapper.createObjectNode().put("PendingWindowInDays", 9), update());

        provisioner.delete(resource, REGION);

        verify(kms).scheduleKeyDeletion(KEY_ID, 9, REGION);
    }

    @Test
    void aPeriodOrWindowOutsideTheRangeFailsBeforeTheKeyIsCreated() {
        ProvisionContext create = new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000",
                "stack");
        for (ObjectNode props : List.of(mapper.createObjectNode().put("RotationPeriodInDays", 89),
                mapper.createObjectNode().put("PendingWindowInDays", 31))) {
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> provisioner.provision(resource(), props, create)).getErrorCode());
        }
        verifyNoInteractions(kms);
    }

    @Test
    void aNewKeyIsCheckedForTheCallerOfTheStackUnlessTheTemplateBypassesTheLockoutCheck() {
        KmsService.GrantCaller caller = new KmsService.GrantCaller("000000000000",
                "arn:aws:iam::000000000000:root", Set.of("arn:aws:iam::000000000000:root"));
        when(kms.callerOf(List.of())).thenReturn(caller);
        when(kms.createKey(any(), any(), any(), any(), any(), any(), anyBoolean(), anyString(), any()))
                .thenReturn(key(""));
        ProvisionContext create = new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000",
                "stack");

        provisioner.provision(resource(), mapper.createObjectNode(), create);

        verify(kms).createKey(any(), any(), any(), any(), any(), any(), anyBoolean(), eq(REGION), eq(caller));
    }

    @Test
    void aNewKeyWhoseTemplateBypassesTheLockoutCheckIsCreatedWithNoCallerToCheck() {
        when(kms.createKey(any(), any(), any(), any(), any(), any(), anyBoolean(), anyString(), any()))
                .thenReturn(key(""));
        ProvisionContext create = new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000",
                "stack");

        provisioner.provision(resource(),
                mapper.createObjectNode().put("BypassPolicyLockoutSafetyCheck", true), create);

        verify(kms).createKey(any(), any(), any(), any(), any(), any(), anyBoolean(), eq(REGION), isNull());
        verify(kms, never()).callerOf(any());
    }

    private static KmsKey rotated(int periodInDays) {
        KmsKey key = key("");
        key.setKeyRotationEnabled(true);
        key.setRotationPeriodInDays(periodInDays);
        return key;
    }

    @Test
    void anUndoThatFailedKeepsTheSnapshotOnTheRestoredResourceForARetry() {
        KmsKey drifted = key("after");
        when(kms.describeKey(KEY_ID, REGION)).thenReturn(key("before"), drifted);
        doThrow(new AwsException("InternalFailure", "disable failed", 500)).when(kms).disableKey(KEY_ID, REGION);
        doThrow(new AwsException("KMSInvalidStateException", "unavailable", 400)).doNothing()
                .when(kms).updateKeyDescription(KEY_ID, "before", REGION);
        StackResource attempted = resource();

        assertThrows(AwsException.class, () -> provisioner.provision(attempted,
                mapper.createObjectNode().put("Description", "after").put("Enabled", false), update()));

        assertTrue(attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        String snapshot = attempted.getAttributes().get(CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR);
        assertNotNull(snapshot, "the failed undo keeps the snapshot it needs");
        // The engine restores the last known-good resource and carries the tracking of the failed attempt onto it.
        StackResource restored = resource();
        provisioner.mergeFailedUpdateResourceTracking(restored, attempted);
        assertEquals(snapshot, restored.getAttributes().get(CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR));

        assertTrue(provisioner.rollbackUpdate(restored), "ContinueUpdateRollback tries the restore again");

        verify(kms, times(2)).updateKeyDescription(KEY_ID, "before", REGION);
        assertNull(restored.getAttributes().get(CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(restored));
    }

    @Test
    void anUndoThatSucceededLeavesNothingToCarry() {
        KmsKey drifted = key("after");
        when(kms.describeKey(KEY_ID, REGION)).thenReturn(key("before"), drifted);
        doThrow(new AwsException("InternalFailure", "disable failed", 500)).when(kms).disableKey(KEY_ID, REGION);
        doNothing().when(kms).updateKeyDescription(anyString(), anyString(), anyString());
        StackResource attempted = resource();

        assertThrows(AwsException.class, () -> provisioner.provision(attempted,
                mapper.createObjectNode().put("Description", "after").put("Enabled", false), update()));
        StackResource restored = resource();
        provisioner.mergeFailedUpdateResourceTracking(restored, attempted);

        verify(kms).updateKeyDescription(KEY_ID, "before", REGION);
        assertFalse(attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertNull(restored.getAttributes().get(CfnRollback.KMS_KEY_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(restored));
    }
}
