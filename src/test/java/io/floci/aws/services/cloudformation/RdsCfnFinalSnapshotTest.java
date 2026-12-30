package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.DbSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the delete of an RDS DB instance or cluster does under {@code DeletionPolicy: Snapshot}: the snapshot is taken
 * before anything is deleted, and one that cannot be taken fails the delete and keeps the instance or cluster.
 */
class RdsCfnFinalSnapshotTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String INSTANCE_SNAPSHOT = "mydb-abcdef0123456789abcdef01";
    private static final String CLUSTER_SNAPSHOT = "mycluster-abcdef0123456789abcdef01";

    private RdsService rdsService;
    private CfnResourceDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        rdsService = mock(RdsService.class);
        dispatcher = dispatcherAllowingEverything();
    }

    private CfnResourceDispatcher dispatcherAllowingEverything() {
        return CfnProvisionerFixture.builder().rds(rdsService, mock(CfnOperationCaller.class)).build();
    }

    /** A dispatcher that checks access, for a caller whose policy allows {@code actions} alone. */
    private CfnResourceDispatcher dispatcherAllowing(String... actions) {
        String policy = """
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")));
        return CfnProvisionerFixture.builder()
                .rds(rdsService, mock(CfnOperationCaller.class))
                .access(CfnResourceAccesses.enforcing(policy))
                .build();
    }

    private static StackResource resource(String type, String physicalId, String deletionPolicy) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Database");
        resource.setResourceType(type);
        resource.setPhysicalId(physicalId);
        resource.setDeletionPolicy(deletionPolicy);
        resource.setStatus("CREATE_COMPLETE");
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    private StackResource instance(String deletionPolicy) {
        return resource("AWS::RDS::DBInstance", "mydb", deletionPolicy);
    }

    private StackResource cluster(String deletionPolicy) {
        return resource("AWS::RDS::DBCluster", "mycluster", deletionPolicy);
    }

    /** RdsService has the instance {@code mydb} on file, with the resource id its snapshot is named for. */
    private DbInstance stubInstanceOnFile() {
        DbInstance onFile = mock(DbInstance.class);
        doReturn("mydb").when(onFile).getDbInstanceIdentifier();
        when(onFile.getDbiResourceId()).thenReturn("db-ABCDEF0123456789ABCDEF01");
        when(rdsService.getDbInstance("mydb", REGION)).thenReturn(onFile);
        return onFile;
    }

    /** RdsService has the cluster {@code mycluster} on file, with the resource id its snapshot is named for. */
    private DbCluster stubClusterOnFile() {
        DbCluster onFile = mock(DbCluster.class);
        when(onFile.getDbClusterResourceId()).thenReturn("cluster-ABCDEF0123456789ABCDEF01");
        when(rdsService.getDbCluster("mycluster", REGION)).thenReturn(onFile);
        return onFile;
    }

    /** A delete that failed left a snapshot of {@code mydb}. */
    private void stubEarlierInstanceSnapshot() {
        DbSnapshot earlier = new DbSnapshot();
        earlier.setDbSnapshotIdentifier(INSTANCE_SNAPSHOT);
        when(rdsService.describeDbSnapshots(null, "mydb", REGION)).thenReturn(List.of(earlier));
    }

    /** A delete that failed left a snapshot of {@code mycluster}. */
    private void stubEarlierClusterSnapshot() {
        DbClusterSnapshot earlier = new DbClusterSnapshot();
        earlier.setDbClusterSnapshotIdentifier(CLUSTER_SNAPSHOT);
        when(rdsService.describeDbClusterSnapshots(null, "mycluster", null, REGION)).thenReturn(List.of(earlier));
    }

    @Test
    void aDbInstanceUnderSnapshotIsSnapshotBeforeItIsDeleted() {
        stubInstanceOnFile();

        dispatcher.delete(instance("Snapshot"), REGION);

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbSnapshot(INSTANCE_SNAPSHOT, "mydb", Map.of(), REGION);
        order.verify(rdsService).deleteDbInstance("mydb", REGION);
    }

    @Test
    void aDbClusterUnderSnapshotIsSnapshotBeforeItIsDeleted() {
        stubClusterOnFile();

        dispatcher.delete(cluster("Snapshot"), REGION);

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbClusterSnapshot(CLUSTER_SNAPSHOT, "mycluster", Map.of(), REGION);
        order.verify(rdsService).deleteDbCluster("mycluster", REGION);
    }

    @Test
    void aDbInstanceWhoseSnapshotCannotBeTakenIsKeptAndTheDeleteFailsWithTheReason() {
        stubInstanceOnFile();
        doThrow(new AwsException("InvalidParameterValue", "SQL Server cannot be snapshot", 400))
                .when(rdsService).createDbSnapshot(any(), eq("mydb"), anyMap(), any());

        AwsException failure = assertThrows(AwsException.class, () -> dispatcher.delete(instance("Snapshot"), REGION));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("Could not take the final snapshot " + INSTANCE_SNAPSHOT),
                failure.getMessage());
        assertTrue(failure.getMessage().contains("SQL Server cannot be snapshot"), failure.getMessage());
        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).deleteDbInstance(any());
    }

    @Test
    void aDbClusterWhoseSnapshotCannotBeTakenIsKeptAndTheDeleteFailsWithTheReason() {
        stubClusterOnFile();
        doThrow(new AwsException("InvalidDBClusterStateFault", "Failed to create snapshot", 400))
                .when(rdsService).createDbClusterSnapshot(any(), eq("mycluster"), anyMap(), any());

        AwsException failure = assertThrows(AwsException.class, () -> dispatcher.delete(cluster("Snapshot"), REGION));

        assertEquals("InvalidDBClusterStateFault", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("Could not take the final snapshot " + CLUSTER_SNAPSHOT),
                failure.getMessage());
        assertTrue(failure.getMessage().contains("Failed to create snapshot"), failure.getMessage());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any(), anyBoolean());
    }

    @Test
    void aSnapshotThatFailsAsNotFoundIsNeverReportedAsAnInstanceAlreadyGone() {
        stubInstanceOnFile();
        doThrow(new AwsException("DBInstanceNotFound", "gone meanwhile", 404))
                .when(rdsService).createDbSnapshot(any(), eq("mydb"), anyMap(), any());

        AwsException failure = assertThrows(AwsException.class, () -> dispatcher.delete(instance("Snapshot"), REGION));

        assertNotEquals(404, failure.getHttpStatus(), "the stack would take a 404 for an instance already gone");
        verify(rdsService, never()).deleteDbInstance(any(), any());
    }

    @Test
    void aSnapshotFoundWhileTheInstanceIsBeingDeletedIsTheFinalOneAndTheInstanceIsDeleted() {
        DbInstance onFile = stubInstanceOnFile();
        when(onFile.getStatus()).thenReturn(DbInstanceStatus.DELETING);
        stubEarlierInstanceSnapshot();

        dispatcher.delete(instance("Snapshot"), REGION);

        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        verify(rdsService, never()).deleteDbSnapshot(any(), any());
        verify(rdsService).deleteDbInstance("mydb", REGION);
    }

    @Test
    void aSnapshotLeftByADeleteThatFailedIsReplacedBeforeTheInstanceIsDeleted() {
        DbInstance onFile = stubInstanceOnFile();
        when(onFile.getStatus()).thenReturn(DbInstanceStatus.AVAILABLE);
        stubEarlierInstanceSnapshot();

        dispatcher.delete(instance("Snapshot"), REGION);

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbSnapshot(INSTANCE_SNAPSHOT + "-2", "mydb", Map.of(), REGION);
        order.verify(rdsService).deleteDbSnapshot(INSTANCE_SNAPSHOT, REGION);
        order.verify(rdsService).deleteDbInstance("mydb", REGION);
    }

    @Test
    void aFreshSnapshotThatCannotBeTakenLeavesTheEarlierOneAndTheInstanceOrCluster() {
        DbInstance instanceOnFile = stubInstanceOnFile();
        when(instanceOnFile.getStatus()).thenReturn(DbInstanceStatus.AVAILABLE);
        stubEarlierInstanceSnapshot();
        doThrow(new AwsException("InvalidDBInstanceState", "Failed to create snapshot", 400))
                .when(rdsService).createDbSnapshot(any(), eq("mydb"), anyMap(), any());
        DbCluster clusterOnFile = stubClusterOnFile();
        when(clusterOnFile.getStatus()).thenReturn(DbInstanceStatus.AVAILABLE);
        stubEarlierClusterSnapshot();
        doThrow(new AwsException("InvalidDBClusterStateFault", "Failed to create snapshot", 400))
                .when(rdsService).createDbClusterSnapshot(any(), eq("mycluster"), anyMap(), any());

        assertThrows(AwsException.class, () -> dispatcher.delete(instance("Snapshot"), REGION));
        assertThrows(AwsException.class, () -> dispatcher.delete(cluster("Snapshot"), REGION));

        verify(rdsService, never()).deleteDbSnapshot(any(), any());
        verify(rdsService, never()).deleteDbClusterSnapshot(any(), any());
        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());
    }

    @Test
    void anInstanceKeepsRunningWhenTheOldSnapshotCannotBeRemoved() {
        DbInstance onFile = stubInstanceOnFile();
        when(onFile.getStatus()).thenReturn(DbInstanceStatus.AVAILABLE);
        stubEarlierInstanceSnapshot();
        doThrow(new AwsException("InvalidDBSnapshotState", "in use", 400))
                .when(rdsService).deleteDbSnapshot(INSTANCE_SNAPSHOT, REGION);

        assertThrows(AwsException.class, () -> dispatcher.delete(instance("Snapshot"), REGION));

        verify(rdsService, never()).deleteDbInstance(any(), any());
    }

    @Test
    void aSnapshotFoundWhileTheClusterIsBeingDeletedIsTheFinalOneAndTheClusterIsDeleted() {
        DbCluster onFile = stubClusterOnFile();
        when(onFile.getStatus()).thenReturn(DbInstanceStatus.DELETING);
        stubEarlierClusterSnapshot();

        dispatcher.delete(cluster("Snapshot"), REGION);

        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
        verify(rdsService, never()).deleteDbClusterSnapshot(any(), any());
        verify(rdsService).deleteDbCluster("mycluster", REGION);
    }

    @Test
    void aClusterSnapshotLeftByADeleteThatFailedIsReplacedBeforeTheClusterIsDeleted() {
        DbCluster onFile = stubClusterOnFile();
        when(onFile.getStatus()).thenReturn(DbInstanceStatus.AVAILABLE);
        stubEarlierClusterSnapshot();

        dispatcher.delete(cluster("Snapshot"), REGION);

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbClusterSnapshot(CLUSTER_SNAPSHOT + "-2", "mycluster", Map.of(), REGION);
        order.verify(rdsService).deleteDbClusterSnapshot(CLUSTER_SNAPSHOT, REGION);
        order.verify(rdsService).deleteDbCluster("mycluster", REGION);
    }

    @Test
    void aDbInstanceAlreadyGoneTakesNoSnapshotAndItsDeleteIsTolerated() {
        when(rdsService.getDbInstance("mydb", REGION))
                .thenThrow(new AwsException("DBInstanceNotFound", "no such instance", 404));
        doThrow(new AwsException("DBInstanceNotFound", "no such instance", 404))
                .when(rdsService).deleteDbInstance("mydb", REGION);

        assertDoesNotThrow(() -> dispatcher.delete(instance("Snapshot"), REGION));

        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
    }

    @Test
    void aDbClusterAlreadyGoneTakesNoSnapshotAndItsDeleteIsTolerated() {
        when(rdsService.getDbCluster("mycluster", REGION))
                .thenThrow(new AwsException("DBClusterNotFoundFault", "no such cluster", 404));
        doThrow(new AwsException("DBClusterNotFoundFault", "no such cluster", 404))
                .when(rdsService).deleteDbCluster("mycluster", REGION);

        assertDoesNotThrow(() -> dispatcher.delete(cluster("Snapshot"), REGION));

        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
    }

    @Test
    void aDbInstanceThatIsAClusterMemberTakesNoSnapshotOfItsOwn() {
        when(stubInstanceOnFile().getDbClusterIdentifier()).thenReturn("mycluster");

        dispatcher.delete(instance("Snapshot"), REGION);

        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        verify(rdsService).deleteDbInstance("mydb", REGION);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"Delete", "RetainExceptOnCreate", "Unrecognized"})
    void aDeleteUnderAnyOtherPolicyTakesNoSnapshot(String policy) {
        stubInstanceOnFile();
        stubClusterOnFile();

        dispatcher.delete(instance(policy), REGION);
        dispatcher.delete(cluster(policy), REGION);

        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
        verify(rdsService).deleteDbInstance("mydb", REGION);
        verify(rdsService).deleteDbCluster("mycluster", REGION);
    }

    @Test
    void aDeleteThatKeepsTheAutomatedBackupsStillTakesTheSnapshotFirst() {
        stubInstanceOnFile();
        stubClusterOnFile();
        StackResource keptInstance = instance("Snapshot");
        keptInstance.getAttributes().put("__FlociDbInstanceDeleteAutomatedBackups", "false");
        StackResource keptCluster = cluster("Snapshot");
        keptCluster.getAttributes().put("__FlociDbClusterDeleteAutomatedBackups", "false");

        dispatcher.delete(keptInstance, REGION);
        dispatcher.delete(keptCluster, REGION);

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbSnapshot(INSTANCE_SNAPSHOT, "mydb", Map.of(), REGION);
        order.verify(rdsService).deleteDbInstance("mydb", REGION, false);
        order.verify(rdsService).createDbClusterSnapshot(CLUSTER_SNAPSHOT, "mycluster", Map.of(), REGION);
        order.verify(rdsService).deleteDbCluster("mycluster", REGION, false);
    }

    @Test
    void aDatabaseWhoseAutomatedBackupCannotBeKeptFailsTheDeleteWithTheReason() {
        AwsException refusal = new AwsException("InvalidDBInstanceState", "Failed to save the automated backup", 400);
        doThrow(refusal).when(rdsService).deleteDbInstance("mydb", REGION, false);
        doThrow(refusal).when(rdsService).deleteDbCluster("mycluster", REGION, false);
        StackResource keptInstance = instance("Delete");
        keptInstance.getAttributes().put("__FlociDbInstanceDeleteAutomatedBackups", "false");
        StackResource keptCluster = cluster("Delete");
        keptCluster.getAttributes().put("__FlociDbClusterDeleteAutomatedBackups", "false");

        for (StackResource kept : List.of(keptInstance, keptCluster)) {
            AwsException failure = assertThrows(AwsException.class, () -> dispatcher.delete(kept, REGION));
            assertTrue(failure.getMessage().contains("Failed to save the automated backup"), failure.getMessage());
        }
    }

    @Test
    void aDeleteIsRefusedBeforeAnythingIsDeletedWhenNobodyMayTakeTheInstanceSnapshot() {
        stubInstanceOnFile();
        StackResource owed = instance("Snapshot");

        Optional<String> refusal = dispatcherAllowing("rds:DeleteDBInstance").deleteRefusal(owed, REGION);

        assertTrue(refusal.isPresent());
        assertTrue(refusal.get().contains("rds:CreateDBSnapshot"), refusal.get());
        AwsException failure = assertThrows(AwsException.class,
                () -> dispatcherAllowing("rds:DeleteDBInstance").delete(owed, REGION));
        assertEquals("AccessDenied", failure.getErrorCode());
        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        verify(rdsService, never()).deleteDbInstance(any(), any());
    }

    @Test
    void aDeleteIsRefusedBeforeAnythingIsDeletedWhenNobodyMayTakeTheClusterSnapshot() {
        stubClusterOnFile();
        StackResource owed = cluster("Snapshot");

        Optional<String> refusal = dispatcherAllowing("rds:DeleteDBCluster").deleteRefusal(owed, REGION);

        assertTrue(refusal.isPresent());
        assertTrue(refusal.get().contains("rds:CreateDBClusterSnapshot"), refusal.get());
        AwsException failure = assertThrows(AwsException.class,
                () -> dispatcherAllowing("rds:DeleteDBCluster").delete(owed, REGION));
        assertEquals("AccessDenied", failure.getErrorCode());
        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());
    }

    @Test
    void aDeleteIsNotRefusedWhenTheSnapshotMayBeTakenOrIsNotOwed() {
        stubInstanceOnFile();
        stubClusterOnFile();

        assertTrue(dispatcherAllowing("rds:DeleteDBInstance", "rds:CreateDBSnapshot")
                .deleteRefusal(instance("Snapshot"), REGION).isEmpty());
        assertTrue(dispatcherAllowing("rds:DeleteDBCluster", "rds:CreateDBClusterSnapshot")
                .deleteRefusal(cluster("Snapshot"), REGION).isEmpty());
        assertTrue(dispatcherAllowing("rds:DeleteDBInstance").deleteRefusal(instance("Delete"), REGION).isEmpty());
        assertTrue(dispatcherAllowing("rds:DeleteDBCluster").deleteRefusal(cluster(null), REGION).isEmpty());
    }

    @Test
    void anInstanceOrClusterAlreadyGoneIsNotAskedForASnapshot() {
        when(rdsService.getDbInstance("mydb", REGION))
                .thenThrow(new AwsException("DBInstanceNotFound", "no such instance", 404));
        when(rdsService.getDbCluster("mycluster", REGION))
                .thenThrow(new AwsException("DBClusterNotFoundFault", "no such cluster", 404));

        assertTrue(dispatcherAllowing("rds:DeleteDBInstance").deleteRefusal(instance("Snapshot"), REGION).isEmpty());
        assertTrue(dispatcherAllowing("rds:DeleteDBCluster").deleteRefusal(cluster("Snapshot"), REGION).isEmpty());
    }

    @Test
    void aCallerWhoMayTakeTheSnapshotHasItTakenBeforeTheInstanceIsDeleted() {
        stubInstanceOnFile();

        dispatcherAllowing("rds:DeleteDBInstance", "rds:CreateDBSnapshot").delete(instance("Snapshot"), REGION);

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbSnapshot(INSTANCE_SNAPSHOT, "mydb", Map.of(), REGION);
        order.verify(rdsService).deleteDbInstance("mydb", REGION);
    }

    @Test
    void aReadReplicaIsDeletedWithoutAFinalSnapshotWhateverItsPolicy() {
        DbInstance replica = stubInstanceOnFile();
        when(replica.hasReadReplicaSource()).thenReturn(true);

        dispatcher.delete(instance("Snapshot"), REGION);

        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        verify(rdsService).deleteDbInstance("mydb", REGION);
    }

    @Test
    void anInstanceUnderTheDefaultPolicyIsSnapshotBeforeItIsDeleted() {
        stubInstanceOnFile();

        dispatcher.delete(byDefault(instance("Snapshot")), REGION);

        InOrder order = inOrder(rdsService);
        order.verify(rdsService).createDbSnapshot(INSTANCE_SNAPSHOT, "mydb", Map.of(), REGION);
        order.verify(rdsService).deleteDbInstance("mydb", REGION);
    }

    @Test
    void aDatabaseFlociCanNeverSnapshotIsDeletedWithoutOneUnderTheDefaultPolicyAlone() {
        DbInstance instance = stubInstanceOnFile();
        DbCluster cluster = stubClusterOnFile();
        when(rdsService.snapshotImpossibleReason(instance)).thenReturn("no dump for the engine");
        when(rdsService.snapshotImpossibleReason(cluster)).thenReturn("it never started");
        CfnResourceDispatcher deletesOnly = dispatcherAllowing("rds:DeleteDBInstance", "rds:DeleteDBCluster");

        deletesOnly.delete(byDefault(instance("Snapshot")), REGION);
        deletesOnly.delete(byDefault(cluster("Snapshot")), REGION);

        verify(rdsService, never()).createDbSnapshot(any(), any(), anyMap(), any());
        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
        verify(rdsService).deleteDbInstance("mydb", REGION);
        verify(rdsService).deleteDbCluster("mycluster", REGION);
    }

    @Test
    void aDatabaseFlociCanNeverSnapshotIsKeptWhenItsTemplateAsksForTheSnapshot() {
        DbInstance instance = stubInstanceOnFile();
        when(rdsService.snapshotImpossibleReason(instance)).thenReturn("no dump for the engine");
        doThrow(new AwsException("InvalidDBInstanceState", "not supported for the engine", 400))
                .when(rdsService).createDbSnapshot(any(), eq("mydb"), anyMap(), any());

        AwsException failure = assertThrows(AwsException.class, () -> dispatcher.delete(instance("Snapshot"), REGION));

        assertTrue(failure.getMessage().contains("not supported for the engine"), failure.getMessage());
        verify(rdsService, never()).deleteDbInstance(any(), any());
    }

    @Test
    void aSnapshotThatFailsKeepsAnInstanceUnderTheDefaultPolicyToo() {
        stubInstanceOnFile();
        doThrow(new AwsException("InvalidDBInstanceState", "pg_dumpall failed", 400))
                .when(rdsService).createDbSnapshot(any(), eq("mydb"), anyMap(), any());

        assertThrows(AwsException.class, () -> dispatcher.delete(byDefault(instance("Snapshot")), REGION));

        verify(rdsService, never()).deleteDbInstance(any(), any());
    }

    /** {@code resource} with the policy its type gives it, its template having set none. */
    private static StackResource byDefault(StackResource resource) {
        resource.setDeletionPolicyByDefault(true);
        return resource;
    }

    @Test
    void aDbClusterGetsTheSnapshotPolicyWhenItsTemplateSetsNone() {
        assertEquals("Snapshot", dispatcher.defaultDeletionPolicy("AWS::RDS::DBCluster", MAPPER.createObjectNode()));
        assertEquals("Snapshot", dispatcher.defaultDeletionPolicy("AWS::RDS::DBCluster", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"Engine\":\"postgres\"}", "{\"DBClusterIdentifier\":\"\"}",
            "{\"DBClusterIdentifier\":null}", "{\"DBClusterIdentifier\":\" \"}"})
    void aDbInstanceWithNoClusterGetsTheSnapshotPolicyWhenItsTemplateSetsNone(String properties) {
        assertEquals("Snapshot",
                dispatcher.defaultDeletionPolicy("AWS::RDS::DBInstance", MAPPER.readTree(properties)));
    }

    @Test
    void aDbInstanceWithNoPropertiesGetsTheSnapshotPolicyWhenItsTemplateSetsNone() {
        assertEquals("Snapshot", dispatcher.defaultDeletionPolicy("AWS::RDS::DBInstance", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"DBClusterIdentifier\":\"orders\"}", "{\"DBClusterIdentifier\":{\"Ref\":\"Cluster\"}}"})
    void aDbInstanceInAClusterGetsNoDefaultPolicy(String properties) {
        assertNull(dispatcher.defaultDeletionPolicy("AWS::RDS::DBInstance", MAPPER.readTree(properties)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS::RDS::DBParameterGroup", "AWS::RDS::DBSubnetGroup", "AWS::DocDB::DBCluster",
            "AWS::Neptune::DBCluster", "AWS::Redshift::Cluster", "AWS::S3::Bucket", "AWS::Unknown::Thing"})
    void everyOtherTypeGetsNoDefaultPolicy(String type) {
        assertNull(dispatcher.defaultDeletionPolicy(type, MAPPER.createObjectNode()));
    }
}
