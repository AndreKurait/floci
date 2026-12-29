package io.floci.aws.services.neptune;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.OlderBuildRecords;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.neptune.NeptuneClient;
import software.amazon.awssdk.services.neptune.model.DBCluster;
import software.amazon.awssdk.services.neptune.model.DBClusterSnapshot;
import software.amazon.awssdk.services.neptune.model.DBInstance;
import software.amazon.awssdk.services.neptune.model.DescribeDbClusterSnapshotsResponse;
import software.amazon.awssdk.services.neptune.model.NeptuneException;
import software.amazon.awssdk.services.neptune.model.Tag;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Actual rds-signed Neptune SDK calls with a real IAM user's narrowly scoped grants. */
@QuarkusTest
@TestProfile(NeptuneClusterSnapshotAuthorizationTest.Profile.class)
class NeptuneClusterSnapshotAuthorizationTest {
    private static final String ALL = IamTestPolicies.allow("\"rds:*\"", "*");

    public static class Profile extends IamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.neptune.mock", "true");
            return overrides;
        }
    }

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final NeptuneClient admin = account.client(NeptuneClient.builder());
    private final AccessKey user = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
    private final NeptuneClient scoped = account.client(NeptuneClient.builder(), user);

    @Test
    void scopedCreateReadRestoreAndDeleteCannotActOnAnotherClusterOrSnapshot() {
        cluster("source");
        cluster("other");
        allow("CreateDBClusterSnapshot", arn("cluster:source"));
        assertDenied(() -> snapshot(scoped, "source", "snapshot"));
        allow("CreateDBClusterSnapshot", arn("cluster:source"), arn("cluster-snapshot:snapshot"));
        assertDenied(() -> snapshot(scoped, "other", "snapshot"));
        assertEquals(List.of(), snapshots());
        snapshot(scoped, "source", "snapshot");
        assertEquals(List.of("snapshot"), snapshots());
        snapshot(admin, "other", "other-snapshot");

        allow("DescribeDBClusterSnapshots", arn("cluster-snapshot:snapshot"));
        assertEquals("source", scoped.describeDBClusterSnapshots(request -> request
                .dbClusterSnapshotIdentifier("snapshot")).dbClusterSnapshots().getFirst().dbClusterIdentifier());
        assertDenied(() -> scoped.describeDBClusterSnapshots(request -> request
                .dbClusterSnapshotIdentifier("other-snapshot")));
        assertDenied(scoped::describeDBClusterSnapshots);

        allow("RestoreDBClusterFromSnapshot", arn("cluster:target"), arn("cluster-snapshot:snapshot"));
        assertDenied(() -> restore("target-other", "snapshot"));
        assertDenied(() -> restore("target", "other-snapshot"));
        assertEquals(Set.of("source", "other"), clusters());
        restore("target", "snapshot");
        assertEquals(Set.of("source", "other", "target"), clusters());

        allow("DeleteDBClusterSnapshot", arn("cluster-snapshot:snapshot"));
        assertDenied(() -> deleteSnapshot("other-snapshot"));
        deleteSnapshot("snapshot");
        assertEquals(List.of("other-snapshot"), snapshots());
        assertEquals(Set.of("source", "other", "target"), clusters());
    }

    /** An ARN is compared letter by letter, as IAM compares it: in another case it names no cluster and no snapshot. */
    @Test
    void anArnInAnotherCaseReachesNeitherAClusterNorASnapshot() {
        String cluster = cluster("source");
        String snapshot = snapshot(admin, "source", "snapshot");
        account.setPolicy(user, IamTestPolicies.both(ALL,
                IamTestPolicies.deny(IamTestPolicies.allow("\"rds:*\"", cluster, snapshot))));
        String snapshotInCapitals = snapshot.replace(":snapshot", ":SNAPSHOT");
        Tag tag = Tag.builder().key("team").value("blue").build();
        assertDenied(() -> deleteSnapshot(snapshot));
        assertDenied(() -> scoped.addTagsToResource(request -> request.resourceName(cluster).tags(tag)));
        assertThrows(NeptuneException.class, () -> deleteSnapshot(snapshotInCapitals));
        assertThrows(NeptuneException.class, () -> restore("target", snapshotInCapitals));
        for (String arn : List.of(cluster.replace(":source", ":SOURCE"), snapshotInCapitals)) {
            assertThrows(NeptuneException.class,
                    () -> scoped.addTagsToResource(request -> request.resourceName(arn).tags(tag)));
            assertThrows(NeptuneException.class,
                    () -> scoped.listTagsForResource(request -> request.resourceName(arn)));
        }
        assertEquals(List.of("snapshot"), snapshots());
        assertEquals(Set.of("source"), clusters());
        for (String arn : List.of(cluster, snapshot)) {
            assertEquals(List.of(), admin.listTagsForResource(request -> request.resourceName(arn)).tagList());
        }
    }

    /** A condition on {@code aws:ResourceTag} reads the tags Neptune keeps on a cluster, an instance and a snapshot. */
    @Test
    void aResourceIsCheckedWithItsTags() {
        Tag red = Tag.builder().key("team").value("red").build();
        admin.createDBCluster(request -> request.dbClusterIdentifier("cluster").engine("neptune").tags(red));
        admin.createDBInstance(request -> request.dbInstanceIdentifier("instance").dbClusterIdentifier("cluster")
                .engine("neptune").dbInstanceClass("db.r5.large").tags(red));
        admin.createDBClusterSnapshot(request -> request.dbClusterIdentifier("cluster")
                .dbClusterSnapshotIdentifier("snapshot").tags(red));
        account.setPolicy(user, IamTestPolicies.both(ALL, IamTestPolicies.deny(
                IamTestPolicies.allowIf(IamTestPolicies.equal("aws:ResourceTag/team", "red"), "\"rds:*\""))));
        assertDenied(() -> deleteSnapshot("snapshot"));
        assertDenied(() -> scoped.deleteDBInstance(request -> request.dbInstanceIdentifier("instance")));
        assertDenied(() -> scoped.deleteDBCluster(request -> request.dbClusterIdentifier("cluster")
                .skipFinalSnapshot(true)));
        admin.removeTagsFromResource(request -> request.tagKeys("team").resourceName(arn("db:instance")));
        scoped.deleteDBInstance(request -> request.dbInstanceIdentifier("instance"));
        assertEquals(List.of("snapshot"), snapshots());
        assertEquals(Set.of("cluster"), clusters());
    }

    /** A name an older build kept with capitals stands for the resource stored under it, one in lower case does not. */
    @Test
    void aNameWithCapitalsIsCheckedAsTheResourceStoredUnderIt() {
        OlderBuildRecords.create("neptune", account.id(), "us-east-1", "CreateDBCluster",
                "DBClusterIdentifier", "Stored", "Engine", "neptune");
        OlderBuildRecords.create("neptune", account.id(), "us-east-1", "CreateDBInstance", "DBInstanceIdentifier",
                "Stored", "DBClusterIdentifier", "Stored", "Engine", "neptune", "DBInstanceClass", "db.r5.large");
        account.setPolicy(user, IamTestPolicies.both(ALL, IamTestPolicies.deny(
                IamTestPolicies.allow("\"rds:*\"", arn("cluster:Stored"), arn("db:Stored")))));
        assertDenied(() -> scoped.describeDBClusters(request -> request.dbClusterIdentifier("Stored")));
        assertDenied(() -> scoped.describeDBInstances(request -> request.dbInstanceIdentifier("Stored")));
        assertDenied(() -> scoped.modifyDBCluster(request -> request.dbClusterIdentifier("Stored")
                .backupRetentionPeriod(2)));
        assertDenied(() -> scoped.deleteDBInstance(request -> request.dbInstanceIdentifier("Stored")));
        assertDenied(() -> snapshot(scoped, "Stored", "snapshot"));
        // In another letter case the name is the one in lower case, which no cluster has yet.
        for (String given : List.of("stored", "STORED")) {
            AwsSdkErrors.assertAwsError("DBClusterNotFoundFault", 404, () -> snapshot(scoped, given, "snapshot"));
        }
        assertEquals(List.of(), snapshots());

        String other = cluster("stored");
        admin.createDBInstance(request -> request.dbInstanceIdentifier("stored").dbClusterIdentifier("stored")
                .engine("neptune").dbInstanceClass("db.r5.large"));
        assertEquals(List.of(other), scoped.describeDBClusters(request -> request.dbClusterIdentifier("stored"))
                .dbClusters().stream().map(DBCluster::dbClusterArn).toList());
        assertEquals(List.of("stored"), scoped.describeDBInstances(request -> request.dbInstanceIdentifier("stored"))
                .dbInstances().stream().map(DBInstance::dbInstanceIdentifier).toList());
        snapshot(scoped, "STORED", "snapshot");
        snapshot(admin, "Stored", "denied-snapshot");
        assertEquals(List.of("snapshot"), names(scoped.describeDBClusterSnapshots(request -> request
                .dbClusterIdentifier("stored"))));
    }

    private void allow(String action, String... resources) {
        account.setPolicy(user, IamTestPolicies.allow("\"rds:" + action + "\"", resources));
    }

    private String arn(String resource) {
        return "arn:aws:rds:us-east-1:" + account.id() + ":" + resource;
    }

    /** The ARN of a new cluster. */
    private String cluster(String name) {
        return admin.createDBCluster(request -> request.dbClusterIdentifier(name).engine("neptune")).dbCluster()
                .dbClusterArn();
    }

    /** The ARN of a new snapshot that {@code caller} takes. */
    private static String snapshot(NeptuneClient caller, String cluster, String name) {
        return caller.createDBClusterSnapshot(request -> request.dbClusterIdentifier(cluster)
                .dbClusterSnapshotIdentifier(name)).dbClusterSnapshot().dbClusterSnapshotArn();
    }

    private void restore(String cluster, String snapshot) {
        scoped.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier(cluster)
                .snapshotIdentifier(snapshot).engine("neptune"));
    }

    private void deleteSnapshot(String name) {
        scoped.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(name));
    }

    private Set<String> clusters() {
        return admin.describeDBClusters().dbClusters().stream().map(DBCluster::dbClusterIdentifier)
                .collect(Collectors.toSet());
    }

    private List<String> snapshots() {
        return names(admin.describeDBClusterSnapshots());
    }

    private static List<String> names(DescribeDbClusterSnapshotsResponse response) {
        return response.dbClusterSnapshots().stream().map(DBClusterSnapshot::dbClusterSnapshotIdentifier).toList();
    }

    private static void assertDenied(Executable call) {
        AwsSdkErrors.assertAwsError("AccessDenied", 403, call);
    }
}
