package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.model.NeptuneClusterSettings;
import io.floci.aws.services.neptune.model.NeptuneClusterSnapshot;
import io.floci.aws.services.rds.RdsFamilyIdentifiers;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NeptuneCfnProvisionerTest extends ClusterSnapshotPolicyCases<NeptuneService> {

    NeptuneCfnProvisionerTest() {
        super(mock(NeptuneService.class), service -> new NeptuneCfnProvisioner(service,
                mock(RdsFamilyIdentifiers.class), mock(CfnOperationCaller.class)), "AWS::Neptune::DBCluster", "Neptune",
                "{\"DBClusterIdentifier\":\"new-name\"}");
    }

    @Override
    void onFile(String id, String resourceId, String status) {
        NeptuneCluster cluster = new NeptuneCluster();
        cluster.setDbClusterIdentifier(id);
        cluster.setDbClusterResourceId(resourceId);
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:" + id);
        cluster.setEndpoint(id + ".cluster.local");
        cluster.setReaderEndpoint(id + ".cluster-ro.local");
        cluster.setPort(8182);
        cluster.setStatus(status);
        doReturn(cluster).when(service).getDbCluster(id);
    }

    @Override
    void onFile(String id, AwsException refusal) {
        doThrow(refusal).when(service).getDbCluster(id);
    }

    @Override
    void takeSnapshot(NeptuneService of, String snapshotId, String clusterId, Map<String, String> tags) {
        of.createDbClusterSnapshot(snapshotId, clusterId, tags);
    }

    @Override
    void deleteSnapshot(NeptuneService of, String snapshotId) {
        of.deleteDbClusterSnapshot(snapshotId);
    }

    @Override
    void deleteCluster(NeptuneService of, String id) {
        of.deleteDbCluster(id);
    }

    @Override
    void snapshotOnFile(String snapshotId, String clusterId) {
        NeptuneClusterSnapshot snapshot = new NeptuneClusterSnapshot(snapshotId, null, clusterId, null, null, false,
                null, null, NeptuneClusterSettings.defaults(), Map.of(), true, null);
        when(service.listDbClusterSnapshots(null, clusterId)).thenReturn(List.of(snapshot));
    }

    @Override
    void verifyNoClusterIsMade() {
        verify(service, never()).createDbCluster(anyString(), any(), anyBoolean(), any(), any(), any());
    }
}
