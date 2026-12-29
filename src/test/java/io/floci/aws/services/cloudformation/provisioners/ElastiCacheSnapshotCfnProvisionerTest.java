package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::ElastiCache::Snapshot} in isolation, as a snapshot is of a group whose container runs. */
class ElastiCacheSnapshotCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:elasticache:us-east-1:000000000000:snapshot:nightly";

    private final ElastiCacheService elastiCache = mock(ElastiCacheService.class);
    private final ElastiCacheKeyAccess keyAccess = mock(ElastiCacheKeyAccess.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final ElastiCacheSnapshotCfnProvisioner provisioner =
            new ElastiCacheSnapshotCfnProvisioner(elastiCache, keyAccess, operationCaller);

    @BeforeEach
    void aSnapshot() {
        ElastiCacheSnapshot snapshot = new ElastiCacheSnapshot();
        snapshot.setArn(ARN);
        snapshot.setSnapshotStatus("available");
        snapshot.setSnapshotSource("manual");
        snapshot.setEngine("valkey");
        when(elastiCache.createSnapshot("nightly", "group", null, Map.of("team", "red"))).thenReturn(snapshot);
        when(elastiCache.getSnapshot("nightly")).thenReturn(snapshot);
    }

    @Test
    void takesTheSnapshotOfTheGroupAndDeletesIt() {
        StackResource created = provision(properties("red"), null);

        assertEquals(ARN, created.getPhysicalId());
        assertEquals(ARN, created.getAttributes().get("Arn"));
        assertEquals("available", created.getAttributes().get("SnapshotStatus"));
        assertEquals("manual", created.getAttributes().get("SnapshotSource"));
        assertEquals("valkey", created.getAttributes().get("Engine"));

        provisioner.delete(created.getResourceType(), ARN, REGION);

        verify(elastiCache).deleteSnapshot("nightly");
    }

    // Catches: a snapshot taken before its key is asked for, or for another caller than the stack's.
    @Test
    void aSnapshotUnderAKeyItsCallerMayNotUseIsNotTaken() {
        Caller caller = Caller.signer("the stack's caller");
        when(operationCaller.caller(REGION)).thenReturn(caller);
        doThrow(new AwsException("AccessDenied", "not authorized", 403)).when(keyAccess).require("CreateSnapshot",
                caller, "a-key", ElastiCacheResourceType.SNAPSHOT, "nightly", REGION);
        String underAKey = properties("red").replace("{\"SnapshotName\"", "{\"KmsKeyId\": \"a-key\", \"SnapshotName\"");

        AwsException refusal = assertThrows(AwsException.class, () -> provision(underAKey, null));

        assertEquals("AccessDenied", refusal.getErrorCode());
        verify(elastiCache, never()).createSnapshot(any(), any(), any(), any());
    }

    @Test
    void anUpdateChangesTheTagsAndARollbackPutsThemBack() {
        when(elastiCache.storedTags(ARN)).thenReturn(Map.of("team", "red", "outside", "1"));

        StackResource updated = provision(properties("blue"), properties("red"));

        verify(elastiCache).addTagsToResource(ARN, Map.of("team", "blue"), REGION);
        verify(elastiCache, never()).createSnapshot(any(), any(), any(), any());
        verify(elastiCache, never()).removeTagsFromResource(any(), any(), any());

        when(elastiCache.storedTags(ARN)).thenReturn(Map.of("team", "blue", "outside", "1"));

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(elastiCache).addTagsToResource(ARN, Map.of("team", "red"), REGION);
        verify(elastiCache, never()).removeTagsFromResource(ARN, List.of("outside"), REGION);
    }

    private static String properties(String team) {
        return """
                {"SnapshotName": "nightly", "ReplicationGroupId": "group", "Tags": [{"Key": "team", "Value": "%s"}]}"""
                .formatted(team);
    }

    private StackResource provision(String properties, String before) {
        StackResource resource = ProvisionContexts.resource("AWS::ElastiCache::Snapshot", "Nightly");
        resource.setPhysicalId(before == null ? null : ARN);
        provisioner.provision(resource, ProvisionContexts.json(properties), ProvisionContexts.standalone(
                resource.getPhysicalId(), before == null ? null : ProvisionContexts.json(before)));
        return resource;
    }
}
