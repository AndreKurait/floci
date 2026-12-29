package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSettings;
import io.floci.aws.services.docdb.model.DocDbClusterSnapshot;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocDbCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TYPE = "AWS::DocDB::DBCluster";
    private static final String SNAPSHOT = "old-name-abcdefghijklmnopqrstuvwx";
    private static final String TEMPLATE = """
            {"DBClusterIdentifier":"new-name","MasterUsername":"admin","MasterUserPassword":"Secret123"}""";

    private final DocDbService service = mock(DocDbService.class);
    private final DocDbCfnProvisioner provisioner = new DocDbCfnProvisioner(service,
            mock(RdsFamilyIdentifiers.class), mock(CfnOperationCaller.class));

    @BeforeEach
    void clustersOnFile() {
        when(service.getDbCluster("old-name")).thenReturn(cluster("old-name", "cluster-ABCDEFGHIJKLMNOPQRSTUVWX"));
        when(service.getDbCluster("new-name")).thenReturn(cluster("new-name", "cluster-ZYXWVUTSRQPONMLKJIHGFEDC"));
    }

    private static DocDbCluster cluster(String id, String resourceId) {
        DocDbCluster cluster = new DocDbCluster();
        cluster.setDbClusterIdentifier(id);
        cluster.setDbClusterResourceId(resourceId);
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:" + id);
        cluster.setEndpoint(id + ".cluster.local");
        cluster.setReaderEndpoint(id + ".cluster-ro.local");
        cluster.setPort(27017);
        return cluster;
    }

    /** A delete that failed left a snapshot of {@code old-name}. */
    private void stubEarlierSnapshot() {
        DocDbClusterSnapshot earlier = new DocDbClusterSnapshot();
        earlier.setDbClusterSnapshotIdentifier(SNAPSHOT);
        when(service.describeDbClusterSnapshots(null, "old-name", null)).thenReturn(List.of(earlier));
    }

    private static JsonNode json(String raw) {
        return MAPPER.readTree(raw);
    }

    private CfnResourceDispatcher dispatcher(CfnResourceAccess access) {
        return new CfnResourceDispatcher(MAPPER, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, access);
    }

    /** An update of {@code old-name} into {@code new-name}, which the template cannot do in place. */
    private StackResource replace(CfnResourceAccess access, String updateReplacePolicy) {
        StackResource resource = dispatcher(access).provision("W", TYPE, json(TEMPLATE),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "test-stack", MAPPER,
                        value -> value),
                "us-east-1", "000000000000", "test-stack", "old-name", Map.of(), event -> { },
                json(TEMPLATE.replace("new-name", "old-name")), null, null, null, null, null, updateReplacePolicy);
        resource.setUpdateReplacePolicy(updateReplacePolicy);
        return resource;
    }

    private StackResource replace(String updateReplacePolicy) {
        StackResource resource = replace(CfnResourceAccesses.unchecked(), updateReplacePolicy);
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        return resource;
    }

    private UpdateCleanupResult cleanUp(StackResource resource) {
        return dispatcher(CfnResourceAccesses.unchecked()).completeUpdate(resource, "us-east-1");
    }

    @Test
    void aReplacedClusterUnderSnapshotIsSnapshotBeforeItIsDeleted() {
        StackResource resource = replace("Snapshot");

        assertTrue(cleanUp(resource).complete());

        InOrder order = inOrder(service);
        order.verify(service).createDbClusterSnapshot("old-name-abcdefghijklmnopqrstuvwx", "old-name", Map.of());
        order.verify(service).deleteDbCluster("old-name");
    }

    @Test
    void aClusterSnapshotThatCannotBeTakenKeepsTheReplacedClusterOwedItsDelete() {
        doThrow(new AwsException("InvalidDBClusterStateFault", "not available", 400))
                .when(service).createDbClusterSnapshot(anyString(), eq("old-name"), anyMap());
        StackResource resource = replace("Snapshot");

        assertFalse(cleanUp(resource).complete());

        verify(service, never()).deleteDbCluster("old-name");
        assertEquals("old-name", provisioner.updateCleanupPhysicalId(resource), "still owed");
    }

    @Test
    void aRetryAfterAFailedDeleteReplacesTheClusterSnapshotWithAFreshOne() {
        doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400)).when(service).deleteDbCluster("old-name");
        StackResource resource = replace("Snapshot");
        assertFalse(cleanUp(resource).complete());
        stubEarlierSnapshot();
        doThrow(new AwsException("DBClusterNotFoundFault", "gone", 404)).when(service).deleteDbCluster("old-name");

        assertTrue(cleanUp(resource).complete());

        InOrder order = inOrder(service);
        order.verify(service).createDbClusterSnapshot(SNAPSHOT, "old-name", Map.of());
        order.verify(service).createDbClusterSnapshot(SNAPSHOT + "-2", "old-name", Map.of());
        order.verify(service).deleteDbClusterSnapshot(SNAPSHOT);
        order.verify(service).deleteDbCluster("old-name");
    }

    @Test
    void aClusterAlreadyGoneIsDeletedWithoutASnapshot() {
        StackResource resource = replace("Snapshot");
        when(service.getDbCluster("old-name")).thenThrow(new AwsException("DBClusterNotFoundFault", "gone", 404));

        assertTrue(cleanUp(resource).complete());

        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
    }

    @Test
    void aReplacedClusterOtherwiseIsDeletedWithoutASnapshot() {
        StackResource deleted = replace("Delete");
        assertTrue(cleanUp(deleted).complete());

        StackResource unset = replace((String) null);
        assertTrue(cleanUp(unset).complete());

        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
        verify(service, times(2)).deleteDbCluster("old-name");
    }

    @Test
    void aRetainedClusterIsNeitherSnapshotNorDeleted() {
        StackResource resource = replace("Retain");

        assertTrue(cleanUp(resource).complete());

        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
        verify(service, never()).deleteDbCluster(anyString());
    }

    @Test
    void aSnapshotIdTooLongForTheServiceIsCutAndStaysUniqueByTheResourceId() {
        String longName = "a".repeat(34) + "-" + "b".repeat(20);
        when(service.getDbCluster(longName)).thenReturn(cluster(longName, "cluster-ABCDEFGHIJKLMNOPQRSTUVWX"));
        StackResource resource = new StackResource();
        resource.setResourceType(TYPE);
        resource.setUpdateReplacePolicy("Snapshot");

        provisioner.displacedDeleter(resource).delete(TYPE, longName, "us-east-1");

        ArgumentCaptor<String> ids = ArgumentCaptor.forClass(String.class);
        verify(service).createDbClusterSnapshot(ids.capture(), eq(longName), anyMap());
        assertEquals("a".repeat(34) + "-abcdefghijklmnopqrstuvwx", ids.getValue());
    }

    private static String policyDenying(String... actions) {
        return """
                {"Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": [%s], "Resource": "*"}]}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")));
    }

    private static void assertRefusedFor(StackResource resource, String action) {
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("AccessDenied", resource.getErrorCode());
        assertTrue(resource.getStatusReason().contains(action), resource.getStatusReason());
    }

    @Test
    void aReplacedClusterIsRefusedBeforeItIsMadeWhenNobodyMayDeleteOrSnapshotItsPredecessor() {
        StackResource noDelete = replace(CfnResourceAccesses.enforcing(policyDenying("rds:DeleteDBCluster")),
                "Snapshot");
        assertRefusedFor(noDelete, "rds:DeleteDBCluster");

        StackResource noSnapshot = replace(CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot")),
                "Snapshot");
        assertRefusedFor(noSnapshot, "rds:CreateDBClusterSnapshot");

        verify(service, never()).createDbCluster(anyString(), any(), anyString(), anyString(), anyBoolean(), any(),
                any(), any());
        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
    }

    @Test
    void aReplacedClusterIsRefusedWhenTheSnapshotItWouldTakeMayNotBeMade() {
        String policy = """
                {"Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": "rds:CreateDBClusterSnapshot",
                  "Resource": "arn:aws:rds:*:*:cluster-snapshot:old-name-*"}]}""";

        StackResource refused = replace(CfnResourceAccesses.enforcing(policy), "Snapshot");

        assertRefusedFor(refused, "rds:CreateDBClusterSnapshot");
        verify(service, never()).createDbCluster(anyString(), any(), anyString(), anyString(), anyBoolean(), any(),
                any(), any());
    }

    @Test
    void aReplacementIsNotAskedForTheSnapshotWhenThePolicyTakesNone() {
        CfnResourceAccess noSnapshot = CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot"));

        StackResource retained = replace(noSnapshot, "Retain");
        assertEquals("CREATE_COMPLETE", retained.getStatus(), retained.getStatusReason());
        StackResource deleted = replace(noSnapshot, "Delete");
        assertEquals("CREATE_COMPLETE", deleted.getStatus(), deleted.getStatusReason());
        StackResource allowed = replace(
                CfnResourceAccesses.enforcing(policyDenying("sqs:SendMessage")), "Snapshot");
        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());

        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
        verify(service, never()).deleteDbCluster(anyString());
    }

    /** A stack's delete of {@code old-name} under {@code deletionPolicy}, by a caller {@code access} decides on. */
    private void deleteWithStack(String deletionPolicy, CfnResourceAccess access) {
        StackResource resource = new StackResource();
        resource.setLogicalId("W");
        resource.setResourceType(TYPE);
        resource.setPhysicalId("old-name");
        resource.setDeletionPolicy(deletionPolicy);
        dispatcher(access).delete(resource, "us-east-1");
    }

    @Test
    void aStackDeleteUnderSnapshotSnapshotsTheClusterBeforeItIsDeleted() {
        deleteWithStack("Snapshot", CfnResourceAccesses.unchecked());

        InOrder order = inOrder(service);
        order.verify(service).createDbClusterSnapshot("old-name-abcdefghijklmnopqrstuvwx", "old-name", Map.of());
        order.verify(service).deleteDbCluster("old-name");
    }

    @Test
    void aStackDeleteKeepsAClusterWhoseSnapshotCannotBeTaken() {
        doThrow(new AwsException("InvalidDBClusterStateFault", "not available", 400))
                .when(service).createDbClusterSnapshot(anyString(), eq("old-name"), anyMap());

        AwsException failure = assertThrows(AwsException.class,
                () -> deleteWithStack("Snapshot", CfnResourceAccesses.unchecked()));

        assertEquals("Could not take the final snapshot old-name-abcdefghijklmnopqrstuvwx of DocumentDB cluster old-name, "
                + "so it was not deleted: not available", failure.getMessage());
        verify(service, never()).deleteDbCluster(anyString());
    }

    @Test
    void aRetriedStackDeleteKeepsTheSnapshotOfAClusterBeingDeletedAndReplacesAnyOther() {
        stubEarlierSnapshot();
        deleteWithStack("Snapshot", CfnResourceAccesses.unchecked());
        InOrder order = inOrder(service);
        order.verify(service).createDbClusterSnapshot(SNAPSHOT + "-2", "old-name", Map.of());
        order.verify(service).deleteDbClusterSnapshot(SNAPSHOT);
        order.verify(service).deleteDbCluster("old-name");

        service.getDbCluster("old-name").setStatus("deleting");
        deleteWithStack("Snapshot", CfnResourceAccesses.unchecked());

        verify(service, times(1)).createDbClusterSnapshot(anyString(), anyString(), anyMap());
        verify(service, times(1)).deleteDbClusterSnapshot(anyString());
        verify(service, times(2)).deleteDbCluster("old-name");
    }

    @Test
    void aFreshSnapshotThatCannotBeTakenLeavesTheEarlierOneAndTheCluster() {
        stubEarlierSnapshot();
        doThrow(new AwsException("InvalidDBClusterStateFault", "not available", 400))
                .when(service).createDbClusterSnapshot(anyString(), eq("old-name"), anyMap());

        assertThrows(AwsException.class, () -> deleteWithStack("Snapshot", CfnResourceAccesses.unchecked()));

        verify(service, never()).deleteDbClusterSnapshot(anyString());
        verify(service, never()).deleteDbCluster(anyString());
    }

    @Test
    void aStackDeleteOfAClusterAlreadyGoneTakesNoSnapshot() {
        when(service.getDbCluster("old-name")).thenThrow(new AwsException("DBClusterNotFoundFault", "gone", 404));

        deleteWithStack("Snapshot", CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot")));

        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
        verify(service).deleteDbCluster("old-name");
    }

    @Test
    void aStackDeleteIsRefusedBeforeTheSnapshotWhenTheCallerMayNotTakeIt() {
        CfnResourceAccess noSnapshot = CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot"));

        AwsException refused = assertThrows(AwsException.class, () -> deleteWithStack("Snapshot", noSnapshot));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("rds:CreateDBClusterSnapshot"), refused.getMessage());
        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
        verify(service, never()).deleteDbCluster(anyString());

        deleteWithStack("Delete", noSnapshot);
        deleteWithStack(null, noSnapshot);
        verify(service, never()).createDbClusterSnapshot(anyString(), anyString(), anyMap());
        verify(service, times(2)).deleteDbCluster("old-name");
    }

    private static final String IN_PLACE = """
            {"DBClusterIdentifier":"old-name","MasterUsername":"admin","MasterUserPassword":"Secret123"%s}""";

    /** An update of {@code old-name} that the template can do in place, from {@code prior} to {@code next}. */
    private StackResource update(CfnResourceAccess access, String prior, String next) {
        return dispatcher(access).provision("W", TYPE, json(IN_PLACE.formatted(next)),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "test-stack", MAPPER,
                        value -> value),
                "us-east-1", "000000000000", "test-stack", "old-name", Map.of(), event -> { },
                json(IN_PLACE.formatted(prior)), null, null, null, null, null, null);
    }

    private DocDbClusterSettings modifiedWith() {
        ArgumentCaptor<DocDbClusterSettings> settings = ArgumentCaptor.forClass(DocDbClusterSettings.class);
        verify(service).modifyDbCluster(eq("old-name"), any(), any(), settings.capture());
        return settings.getValue();
    }

    // Catches: a CopyTagsToSnapshot that an update does not hand to the service.
    @Test
    void aChangedCopyTagsToSnapshotIsHandedToTheCluster() {
        StackResource updated = update(CfnResourceAccesses.unchecked(), "", ",\"CopyTagsToSnapshot\":true");

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals(Boolean.TRUE, modifiedWith().copyTagsToSnapshot());
    }

    // Catches: a changed CopyTagsToSnapshot that modifies the cluster for a caller who may not.
    @Test
    void aChangedCopyTagsToSnapshotIsRefusedBeforeTheClusterIsModifiedWhenNobodyMayModifyIt() {
        CfnResourceAccess noModify = CfnResourceAccesses.enforcing(policyDenying("rds:ModifyDBCluster"));

        StackResource refused = update(noModify, ",\"CopyTagsToSnapshot\":false", ",\"CopyTagsToSnapshot\":true");

        assertRefusedFor(refused, "rds:ModifyDBCluster");
        verify(service, never()).modifyDbCluster(anyString(), any(), any(), any());
        verify(service, never()).addTagsToResource(anyString(), anyMap());
        verify(service, never()).removeTagsFromResource(anyString(), any());
    }

    // Catches: an unchanged CopyTagsToSnapshot that is asked for the modify action again.
    @Test
    void anUnchangedCopyTagsToSnapshotNeedsNoModifyAction() {
        CfnResourceAccess noModify = CfnResourceAccesses.enforcing(policyDenying("rds:ModifyDBCluster"));

        StackResource updated = update(noModify, ",\"CopyTagsToSnapshot\":true",
                ",\"CopyTagsToSnapshot\":true,\"Tags\":[{\"Key\":\"stage\",\"Value\":\"b\"}]");

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals(Boolean.TRUE, modifiedWith().copyTagsToSnapshot());
    }

    // Catches: a rollback that leaves the cluster with the CopyTagsToSnapshot the failed update gave it.
    @Test
    void aRollbackPutsBackTheCopyTagsToSnapshotTheClusterHad() {
        DocDbCluster held = service.getDbCluster("old-name");
        held.setCopyTagsToSnapshot(false);
        StackResource updated = update(CfnResourceAccesses.unchecked(), "", ",\"CopyTagsToSnapshot\":true");
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        held.setCopyTagsToSnapshot(true);
        clearInvocations(service);

        assertTrue(provisioner.rollbackUpdate(updated));

        assertEquals(Boolean.FALSE, modifiedWith().copyTagsToSnapshot());
    }
}
