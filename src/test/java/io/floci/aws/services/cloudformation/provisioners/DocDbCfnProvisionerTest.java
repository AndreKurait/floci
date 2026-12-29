package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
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
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocDbCfnProvisionerTest extends ClusterSnapshotPolicyCases<DocDbService> {

    DocDbCfnProvisionerTest() {
        super(mock(DocDbService.class), service -> new DocDbCfnProvisioner(service, mock(RdsFamilyIdentifiers.class),
                mock(CfnOperationCaller.class)), "AWS::DocDB::DBCluster", "DocumentDB", """
                {"DBClusterIdentifier":"new-name","MasterUsername":"admin","MasterUserPassword":"Secret123"}""");
    }

    @Override
    void onFile(String id, String resourceId, String status) {
        DocDbCluster cluster = new DocDbCluster();
        cluster.setDbClusterIdentifier(id);
        cluster.setDbClusterResourceId(resourceId);
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:" + id);
        cluster.setEndpoint(id + ".cluster.local");
        cluster.setReaderEndpoint(id + ".cluster-ro.local");
        cluster.setPort(27017);
        cluster.setStatus(status);
        doReturn(cluster).when(service).getDbCluster(id);
    }

    @Override
    void onFile(String id, AwsException refusal) {
        doThrow(refusal).when(service).getDbCluster(id);
    }

    @Override
    void takeSnapshot(DocDbService of, String snapshotId, String clusterId, Map<String, String> tags) {
        of.createDbClusterSnapshot(snapshotId, clusterId, tags);
    }

    @Override
    void deleteSnapshot(DocDbService of, String snapshotId) {
        of.deleteDbClusterSnapshot(snapshotId);
    }

    @Override
    void deleteCluster(DocDbService of, String id) {
        of.deleteDbCluster(id);
    }

    @Override
    void snapshotOnFile(String snapshotId, String clusterId) {
        DocDbClusterSnapshot snapshot = new DocDbClusterSnapshot();
        snapshot.setDbClusterSnapshotIdentifier(snapshotId);
        when(service.describeDbClusterSnapshots(null, clusterId, null)).thenReturn(List.of(snapshot));
    }

    @Override
    void verifyNoClusterIsMade() {
        verify(service, never()).createDbCluster(anyString(), any(), anyString(), anyString(), anyBoolean(), any(),
                any(), any());
    }

    private static final String IN_PLACE = """
            {"DBClusterIdentifier":"old-name","MasterUsername":"admin","MasterUserPassword":"Secret123"%s}""";

    /** An update of {@code old-name} that the template can do in place, from {@code prior} to {@code next}. */
    private StackResource update(CfnResourceAccess access, String prior, String next) {
        return dispatcher(access).provision("W", "AWS::DocDB::DBCluster", json(IN_PLACE.formatted(next)),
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
