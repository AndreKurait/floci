package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A restore or a read replica that leaves its engine or its class out takes its source's, which botocore documents as
 * the member's default, and is checked with it, as one that gives them is with what it gives.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RdsRestoreSourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ENGINE = "rds:DatabaseEngine";
    private static final String CLASS = "rds:DatabaseClass";
    private static final String STORAGE = "rds:StorageSize";

    /** What a DB instance is made from, as a template names it, and as a request of each operation does. */
    enum Source {
        SNAPSHOT("DBSnapshotIdentifier"),
        INSTANCE("SourceDBInstanceIdentifier"),
        RESOURCE_ID("SourceDbiResourceId"),
        BACKUPS("SourceDBInstanceAutomatedBackupsArn");

        private final String member;

        Source(String member) {
            this.member = member;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String source = "restore-source-" + UUID.randomUUID().toString().substring(0, 8);
    private final String target = source + "-target";
    private final String snapshot = source + "-snapshot";
    private RdsClient root;
    private RdsClient limited;
    private CloudFormationClient stacks;
    private CloudFormationClient limitedStacks;
    private String user;

    @BeforeEach
    void makeTheSource() {
        user = "restore-user-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), user);
        root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
        limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(), credentials.secretAccessKey(),
                Region.US_EAST_1);
        stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        limitedStacks = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        root.createDBInstance(request -> request.dbInstanceIdentifier(source).engine("postgres")
                .dbInstanceClass("db.t3.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("Password12345").backupRetentionPeriod(1));
        root.createDBSnapshot(request -> request.dbInstanceIdentifier(source).dbSnapshotIdentifier(snapshot));
    }

    @AfterEach
    void removeTheSource() {
        root.deleteDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot));
        root.deleteDBInstance(request -> request.dbInstanceIdentifier(source).skipFinalSnapshot(true));
        root.close();
        limited.close();
        stacks.close();
        limitedStacks.close();
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void aRestoreIsCheckedWithWhatItTakesFromItsSource(Source from) {
        String named = named(from);
        refuse(ENGINE, "postgres");
        denied(() -> restore(from, named, null));
        refuse(CLASS, "db.t3.small");
        denied(() -> restore(from, named, null));
        // What the request gives goes before what its source has.
        restore(from, named, "db.t3.micro");
        removeTarget();
        refuse(CLASS, "db.t3.micro");
        restore(from, named, null);
        removeTarget();
        refuse(ENGINE, "mysql");
        restore(from, named, null);
        removeTarget();
    }

    /** It is checked with the engine it asks for, and a user who may not make one of its source's gets none by it. */
    @ParameterizedTest
    @EnumSource(Source.class)
    void aRestoreAskingForAnotherEngineMakesNoneOfItsSources(Source from) {
        String named = named(from);
        refuse(ENGINE, "mysql");
        denied(() -> restore(from, named, null, "mysql"));
        refuse(ENGINE, "postgres");
        denied(() -> restore(from, named, null, "Postgres"));
        assertEquals("InvalidParameterCombination", refusal(() -> restore(from, named, null, "mysql")));
        assertEquals("DBInstanceNotFound", refusal(() -> root.describeDBInstances(
                request -> request.dbInstanceIdentifier(target))));
    }

    /** MariaDB made from a MySQL 5.7 snapshot is checked as MariaDB, by a request and by a stack. */
    @Test
    void aMysqlSnapshotRestoredAsMariadbIsCheckedAsMariadb() {
        String mysql = source + "-mysql";
        root.createDBInstance(request -> request.dbInstanceIdentifier(mysql).engine("mysql").engineVersion("5.7")
                .dbInstanceClass("db.t3.small").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("Password12345"));
        root.createDBSnapshot(request -> request.dbInstanceIdentifier(mysql).dbSnapshotIdentifier(mysql));
        try {
            String asMariadb = ", \"Engine\": \"mariadb\"";
            refuse(ENGINE, "mariadb");
            denied(() -> restore(Source.SNAPSHOT, mysql, null, "mariadb"));
            String reasons = stack(Source.SNAPSHOT.member, mysql, asMariadb, "ROLLBACK_COMPLETE");
            assertTrue(reasons.contains("is not authorized to perform: rds:RestoreDBInstance"), reasons);
            refuse(ENGINE, "mysql");
            restore(Source.SNAPSHOT, mysql, null, "mariadb");
            assertEquals("mariadb", root.describeDBInstances(request -> request.dbInstanceIdentifier(target))
                    .dbInstances().getFirst().engine());
            removeTarget();
            stack(Source.SNAPSHOT.member, mysql, asMariadb, "CREATE_COMPLETE");
        } finally {
            root.deleteDBSnapshot(request -> request.dbSnapshotIdentifier(mysql));
            root.deleteDBInstance(request -> request.dbInstanceIdentifier(mysql).skipFinalSnapshot(true));
        }
    }

    /** A deleted instance has what its retained backup holds, though another instance has taken its name and ARN. */
    @Test
    void aDeletedSourceNamedByItsResourceIdIsCheckedWithWhatItHad() {
        String id = named(Source.RESOURCE_ID);
        root.deleteDBInstance(request -> request.dbInstanceIdentifier(source).skipFinalSnapshot(true)
                .deleteAutomatedBackups(false));
        root.createDBInstance(request -> request.dbInstanceIdentifier(source).engine("mysql")
                .dbInstanceClass("db.t3.large").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("Password12345"));
        try {
            refuse(CLASS, "db.t3.small");
            denied(() -> restore(Source.RESOURCE_ID, id, null));
            refuse(ENGINE, "postgres");
            denied(() -> restore(Source.RESOURCE_ID, id, null));
            refuse(CLASS, "db.t3.large");
            restore(Source.RESOURCE_ID, id, null);
            removeTarget();
            refuse(ENGINE, "mysql");
            restore(Source.RESOURCE_ID, id, null);
            removeTarget();
        } finally {
            root.deleteDBInstanceAutomatedBackup(request -> request.dbiResourceId(id));
        }
    }

    /** "If this parameter isn't specified, the IOPS value is taken from the backup", and one that has none has 0. */
    @Test
    void aRestoredSnapshotIsCheckedWithItsIops() {
        String provisioned = snapshot + "-io1";
        root.modifyDBInstance(request -> request.dbInstanceIdentifier(source).allocatedStorage(100).storageType("io1")
                .iops(2000));
        root.createDBSnapshot(request -> request.dbInstanceIdentifier(source).dbSnapshotIdentifier(provisioned));
        try {
            refuse("rds:Piops", "2000");
            denied(() -> restore(Source.SNAPSHOT, provisioned, null));
            limited.restoreDBInstanceFromDBSnapshot(request -> request.dbInstanceIdentifier(target)
                    .dbSnapshotIdentifier(provisioned).iops(3000));
            removeTarget();
            restore(Source.SNAPSHOT, snapshot, null);
            removeTarget();
            refuse("rds:Piops", "0");
            denied(() -> restore(Source.SNAPSHOT, snapshot, null));
            restore(Source.SNAPSHOT, provisioned, null);
            removeTarget();
        } finally {
            root.deleteDBSnapshot(request -> request.dbSnapshotIdentifier(provisioned));
        }
    }

    /** A policy on the IOPS does not take one on io1 whose IOPS nobody named for one that has none. */
    @Test
    void aSnapshotThatDoesNotSayItsIopsGivesNone() {
        String unknown = snapshot + "-io2";
        root.modifyDBInstance(request -> request.dbInstanceIdentifier(source).allocatedStorage(100).storageType("io2"));
        root.createDBSnapshot(request -> request.dbInstanceIdentifier(source).dbSnapshotIdentifier(unknown));
        try {
            allowOnlyWithoutIops();
            denied(() -> restore(Source.SNAPSHOT, unknown, null));
            restore(Source.SNAPSHOT, snapshot, null);
            removeTarget();
        } finally {
            root.deleteDBSnapshot(request -> request.dbSnapshotIdentifier(unknown));
        }
    }

    /** The reference lists the key for the DB instance made and not for the snapshot, so the statement names the first. */
    private void allowOnlyWithoutIops() {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "restores", """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": "rds:RestoreDBInstance*", "Resource": "arn:aws:rds:*:*:db:*",
                  "Condition": {"NumericNotEquals": {"rds:Piops": "0"}}}]}""");
    }

    /** A member given without a value is left out, as the restore reads it. */
    @Test
    void aBlankClassIsTheSources() {
        refuse(CLASS, "db.t3.small");
        denied(() -> restore(Source.SNAPSHOT, snapshot, ""));
        denied(() -> restore(Source.INSTANCE, source, ""));
        denied(() -> limited.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier(target)
                .sourceDBInstanceIdentifier(source).dbInstanceClass("")));
    }

    /** The reference lists no engine on a replica, so a policy on it does not reach one, and lists its class. */
    @Test
    void aReadReplicaIsCheckedWithItsSourcesClass() {
        refuse(CLASS, "db.t3.small");
        denied(() -> limited.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier(target)
                .sourceDBInstanceIdentifier(source)));
        refuse(CLASS, "db.t3.micro");
        limited.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier(target)
                .sourceDBInstanceIdentifier(source));
        removeTarget();
    }

    /** A replica is made of its source by an ARN naming no Region or another partition too, and is checked with it. */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:rds:us-east-1", "arn:aws-cn:rds:us-east-1", "arn:aws:rds:", "arn:aws-cn:rds:"})
    void aReadReplicaIsCheckedWithItsSourcesClassHoweverItsArnIsSpelled(String prefix) {
        String arn = prefix + ":" + ACCOUNT + ":db:" + source;
        refuse(CLASS, "db.t3.small");
        denied(() -> replicate(arn));
        allowUnless(CLASS, "db.t3.small");
        denied(() -> replicate(arn));
        allowUnless(CLASS, "db.t3.micro");
        replicate(arn);
        removeTarget();
    }

    /** RDS keeps its names in lower case, so one in capitals finds the source, and it is checked with what that has. */
    @Test
    void aSourceNamedInCapitalsIsCheckedWithWhatItHas() {
        String instance = source.toUpperCase(Locale.ROOT);
        String taken = snapshot.toUpperCase(Locale.ROOT);
        List<Runnable> requests = List.of(() -> restore(Source.SNAPSHOT, taken, null),
                () -> restore(Source.INSTANCE, instance, null), () -> replicate(instance));
        refuse(CLASS, "db.t3.small");
        requests.forEach(RdsRestoreSourceIamIntegrationTest::denied);
        refuse(CLASS, "db.t3.micro");
        requests.forEach(request -> {
            request.run();
            removeTarget();
        });
    }

    /** Every name Floci holds an instance or a snapshot under is read whole, one spelled as another's ARN too. */
    @Test
    void aSourceIsReadByItsWholeName() {
        String large = source + ":b";
        root.createDBInstance(request -> request.dbInstanceIdentifier(large).engine("postgres")
                .dbInstanceClass("db.t3.large").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("Password12345"));
        List<String> names = List.of(snapshot + ":b", snapshot + "/b",
                "arn:aws:rds:us-east-1:" + ACCOUNT + ":snapshot:" + snapshot);
        names.forEach(name -> root.createDBSnapshot(request -> request.dbInstanceIdentifier(large)
                .dbSnapshotIdentifier(name)));
        try {
            refuse(CLASS, "db.t3.large");
            denied(() -> replicate(large));
            denied(() -> limited.rebootDBInstance(request -> request.dbInstanceIdentifier(large)));
            names.forEach(name -> denied(() -> restore(Source.SNAPSHOT, name, null)));
            refuse(CLASS, "db.t3.small");
            replicate(large);
            removeTarget();
            for (String name : names) {
                restore(Source.SNAPSHOT, name, null);
                removeTarget();
            }
        } finally {
            names.forEach(name -> root.deleteDBSnapshot(request -> request.dbSnapshotIdentifier(name)));
            root.deleteDBInstance(request -> request.dbInstanceIdentifier(large).skipFinalSnapshot(true));
        }
    }

    private void replicate(String from) {
        limited.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier(target)
                .sourceDBInstanceIdentifier(from));
    }

    /** The user may make a read replica unless its {@code key} is {@code value}. */
    private void allowUnless(String key, String value) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "restores", """
                {"Version": "2012-10-17", "Statement": [
                 {"Effect": "Allow", "Action": "rds:CreateDBInstanceReadReplica", "Resource": "*",
                  "Condition": {"StringNotEquals": {"%s": "%s"}}}]}""".formatted(key, value));
    }

    /** The replica is checked with the class of its cluster and on the cluster, and a stack's as the request is. */
    @Test
    void aReadReplicaOfAClusterIsCheckedWithTheClusterAndItsClass() {
        String cluster = source + "-pool";
        String arn = root.createDBCluster(request -> request.dbClusterIdentifier(cluster).engine("postgres")
                .dbClusterInstanceClass("db.m5d.large").allocatedStorage(100).masterUsername("dbadmin")
                .masterUserPassword("Password12345")).dbCluster().dbClusterArn();
        try {
            Runnable replicate = () -> limited.createDBInstanceReadReplica(request -> request
                    .dbInstanceIdentifier(target).sourceDBClusterIdentifier(cluster));
            refuse(CLASS, "db.m5d.large");
            denied(replicate);
            String reasons = stack("SourceDBClusterIdentifier", cluster, "", "ROLLBACK_COMPLETE");
            assertTrue(reasons.contains("is not authorized to perform: rds:CreateDBInstanceReadReplica"), reasons);
            List<Runnable> otherwise = Stream.of(cluster.toUpperCase(Locale.ROOT), arn,
                    arn.replace("arn:aws:", "arn:aws-cn:")).<Runnable>map(given ->
                    () -> limited.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier(target)
                            .sourceDBClusterIdentifier(given))).toList();
            otherwise.forEach(RdsRestoreSourceIamIntegrationTest::denied);
            allowUnless(CLASS, "db.m5d.large");
            otherwise.forEach(RdsRestoreSourceIamIntegrationTest::denied);
            refuseOn(arn);
            otherwise.forEach(RdsRestoreSourceIamIntegrationTest::denied);
            denied(replicate);
            stack("SourceDBClusterIdentifier", cluster, "", "ROLLBACK_COMPLETE");
            refuse(CLASS, "db.t3.small");
            replicate.run();
            removeTarget();
            otherwise.forEach(request -> {
                request.run();
                removeTarget();
            });
            stack("SourceDBClusterIdentifier", cluster, "", "CREATE_COMPLETE");
        } finally {
            root.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
        }
    }

    private void refuseOn(String arn) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "restores", """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": "rds:CreateDBInstanceReadReplica", "Resource": "%s"}]}"""
                .formatted(arn));
    }

    @Test
    void theSnapshotOfAClusterGivesItsEngineItsDatabaseAndTheClassOfItsInstances() {
        String cluster = source + "-cluster";
        root.createDBCluster(request -> request.dbClusterIdentifier(cluster).engine("mysql").allocatedStorage(100)
                .databaseName("orders").dbClusterInstanceClass("db.m5d.large").masterUsername("dbadmin")
                .masterUserPassword("Password12345"));
        root.createDBClusterSnapshot(request -> request.dbClusterIdentifier(cluster)
                .dbClusterSnapshotIdentifier(cluster));
        try {
            Runnable restore = () -> limited.restoreDBInstanceFromDBSnapshot(request -> request
                    .dbInstanceIdentifier(target).dbClusterSnapshotIdentifier(cluster));
            refuse(ENGINE, "mysql");
            denied(restore);
            refuse(CLASS, "db.m5d.large");
            denied(restore);
            refuse("rds:DatabaseName", "orders");
            denied(restore);
            refuse(ENGINE, "postgres");
            restore.run();
            assertEquals("orders", root.describeDBInstances(request -> request.dbInstanceIdentifier(target))
                    .dbInstances().getFirst().dbName());
            removeTarget();
        } finally {
            root.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(cluster));
            root.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
        }
    }

    /** A cluster restored from a snapshot or another cluster is checked with the storage, IOPS and class it takes. */
    @Test
    void aRestoredClusterIsCheckedWithWhatItTakesFromItsSource() {
        String cluster = source + "-pool";
        DBCluster made = makeCluster(root, cluster, "db.m5d.large", 100, 1000);
        String arn = made.dbClusterArn();
        String id = made.dbClusterResourceId();
        String taken = root.createDBClusterSnapshot(request -> request.dbClusterIdentifier(cluster)
                .dbClusterSnapshotIdentifier(cluster)).dbClusterSnapshot().dbClusterSnapshotArn();
        List<Runnable> snapshots = Stream.of(cluster, cluster.toUpperCase(Locale.ROOT), taken)
                .<Runnable>map(given -> () -> restoreCluster(given, "postgres")).toList();
        List<Runnable> clusters = Stream.concat(Stream.of(cluster, cluster.toUpperCase(Locale.ROOT), arn,
                arn.replace("arn:aws:", "arn:aws-cn:")).<Runnable>map(given -> () -> limited
                .restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier(target)
                        .sourceDBClusterIdentifier(given).useLatestRestorableTime(true))),
                Stream.of(() -> restoreClusterById(id))).toList();
        // A DB snapshot is named by its ARN alone.
        Runnable instance = () -> restoreCluster("arn:aws:rds:us-east-1:" + ACCOUNT + ":snapshot:" + snapshot,
                "aurora-postgresql");
        List<Runnable> all = Stream.of(snapshots, clusters, List.of(instance)).flatMap(List::stream).toList();
        try {
            for (String[] refused : new String[][]{{CLASS, "db.m5d.large"}, {STORAGE, "100"}}) {
                refuse(refused[0], refused[1]);
                snapshots.forEach(RdsRestoreSourceIamIntegrationTest::denied);
                clusters.forEach(RdsRestoreSourceIamIntegrationTest::denied);
                assertTrue(clusterStack("SnapshotIdentifier", cluster, "ROLLBACK_COMPLETE")
                        .contains("is not authorized to perform: rds:RestoreDBClusterFromSnapshot"), refused[0]);
                assertTrue(clusterStack("SourceDBClusterIdentifier", cluster, "ROLLBACK_COMPLETE")
                        .contains("is not authorized to perform: rds:RestoreDBClusterToPointInTime"), refused[0]);
                assertTrue(clusterStack("SourceDbClusterResourceId", id, "ROLLBACK_COMPLETE")
                        .contains("is not authorized to perform: rds:RestoreDBClusterToPointInTime"), refused[0]);
            }
            refuse("rds:Piops", "1000");
            clusters.forEach(RdsRestoreSourceIamIntegrationTest::denied);
            refuse(STORAGE, "20");
            denied(instance);
            refuse(STORAGE, "21");
            all.forEach(request -> {
                request.run();
                removeCluster(target);
            });
            clusterStack("SnapshotIdentifier", cluster, "CREATE_COMPLETE");
            clusterStack("SourceDBClusterIdentifier", cluster, "CREATE_COMPLETE");
            clusterStack("SourceDbClusterResourceId", id, "CREATE_COMPLETE");
        } finally {
            root.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(cluster));
            removeCluster(cluster);
        }
    }

    /** A deleted cluster has what its retained backup holds, though another cluster has taken its name and ARN. */
    @Test
    void aDeletedClusterNamedByItsResourceIdIsCheckedWithWhatItHad() {
        String cluster = source + "-pool";
        String id = makeCluster(root, cluster, "db.m5d.large", 100, 1000).dbClusterResourceId();
        root.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true)
                .deleteAutomatedBackups(false));
        makeCluster(root, cluster, "db.m6gd.large", 200, 2000);
        try {
            for (String[] had : new String[][]{{CLASS, "db.m5d.large"}, {STORAGE, "100"}, {"rds:Piops", "1000"}}) {
                refuse(had[0], had[1]);
                denied(() -> restoreClusterById(id));
            }
            for (String[] has : new String[][]{{CLASS, "db.m6gd.large"}, {STORAGE, "200"}, {"rds:Piops", "2000"}}) {
                refuse(has[0], has[1]);
                restoreClusterById(id);
                removeCluster(target);
            }
        } finally {
            root.deleteDBClusterAutomatedBackup(request -> request.dbClusterResourceId(id));
            removeCluster(cluster);
        }
    }

    /** A deleted Aurora cluster has no Provisioned IOPS, as a live one has none, whatever has its name now. */
    @Test
    void aDeletedAuroraClusterNamedByItsResourceIdIsRestoredWithoutIops() {
        String cluster = source + "-aurora";
        String id = root.createDBCluster(request -> request.dbClusterIdentifier(cluster).engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("Password12345")).dbCluster().dbClusterResourceId();
        restoreWithoutIops(id);
        root.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true)
                .deleteAutomatedBackups(false));
        try {
            restoreWithoutIops(id);
            makeCluster(root, cluster, "db.m5d.large", 100, 1000);
            try {
                restoreWithoutIops(id);
            } finally {
                removeCluster(cluster);
            }
        } finally {
            root.deleteDBClusterAutomatedBackup(request -> request.dbClusterResourceId(id));
        }
    }

    private void restoreWithoutIops(String id) {
        refuse("rds:Piops", "0");
        denied(() -> restoreClusterById(id));
        refuse("rds:Piops", "1000");
        restoreClusterById(id);
        removeCluster(target);
    }

    /** A resource ID of no cluster of the caller gives nothing, and the request is refused for that. */
    @Test
    void aClusterOfAnotherAccountNamedByItsResourceIdIsNotFound() {
        String cluster = source + "-pool";
        try (RdsClient other = AwsTestClients.create(RdsClient.builder(), "111122223333", Region.US_EAST_1)) {
            String theirs = makeCluster(other, cluster, "db.m5d.large", 100, 1000).dbClusterResourceId();
            String own = makeCluster(root, cluster, "db.m5d.large", 100, 1000).dbClusterResourceId();
            try {
                refuse(STORAGE, "100");
                for (String id : List.of(theirs, own.toLowerCase(Locale.ROOT), "cluster-NONE")) {
                    assertEquals("DBClusterNotFoundFault", refusal(() -> restoreClusterById(id)), id);
                }
            } finally {
                removeCluster(cluster);
                other.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
            }
        }
    }

    private static DBCluster makeCluster(RdsClient account, String cluster, String instanceClass, int storage,
                                         int iops) {
        return account.createDBCluster(request -> request.dbClusterIdentifier(cluster).engine("postgres")
                .dbClusterInstanceClass(instanceClass).allocatedStorage(storage).storageType("io1").iops(iops)
                .masterUsername("dbadmin").masterUserPassword("Password12345")).dbCluster();
    }

    private void restoreClusterById(String id) {
        limited.restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier(target)
                .sourceDbClusterResourceId(id).useLatestRestorableTime(true));
    }

    /** A DocumentDB or Neptune cluster has no Provisioned IOPS, and one restored from its snapshot is made with 0. */
    @ParameterizedTest
    @ValueSource(strings = {"docdb", "neptune"})
    void aClusterOfAnotherServiceIsRestoredWithoutIops(String engine) {
        String cluster = source + "-" + engine;
        root.createDBCluster(request -> request.dbClusterIdentifier(cluster).engine(engine).masterUsername("dbadmin")
                .masterUserPassword("Password12345"));
        String taken = root.createDBClusterSnapshot(request -> request.dbClusterIdentifier(cluster)
                .dbClusterSnapshotIdentifier(cluster)).dbClusterSnapshot().dbClusterSnapshotArn();
        try {
            for (String given : List.of(cluster, taken)) {
                refuse("rds:Piops", "0");
                denied(() -> restoreCluster(given, engine));
                refuse("rds:Piops", "1000");
                restoreCluster(given, engine);
                removeCluster(target);
            }
            if ("docdb".equals(engine)) {
                Runnable then = () -> limited.restoreDBClusterToPointInTime(request -> request
                        .dbClusterIdentifier(target).sourceDBClusterIdentifier(cluster.toUpperCase(Locale.ROOT))
                        .useLatestRestorableTime(true));
                refuse("rds:Piops", "0");
                denied(then);
                refuse("rds:Piops", "1000");
                then.run();
                removeCluster(target);
            }
        } finally {
            root.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(cluster));
            removeCluster(cluster);
        }
    }

    private String clusterStack(String member, String named, String status) {
        String time = "SnapshotIdentifier".equals(member) ? "" : ", \"UseLatestRestorableTime\": true";
        return stack("DBCluster", "\"DBClusterIdentifier\": \"%s\", \"Engine\": \"postgres\", \"%s\": \"%s\"%s"
                .formatted(target, member, named, time), status);
    }

    private void restoreCluster(String from, String engine) {
        limited.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier(target).snapshotIdentifier(from)
                .engine(engine));
    }

    private void removeCluster(String cluster) {
        root.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
    }

    /** A source there is none of gives nothing, and the request is refused for that. */
    @Test
    void aRestoreOfNothingIsAnsweredThatThereIsNone() {
        refuse(ENGINE, "postgres");
        assertEquals("DBSnapshotNotFound", refusal(() -> restore(Source.SNAPSHOT, "none", null)));
        assertEquals("DBInstanceNotFound", refusal(() -> restore(Source.RESOURCE_ID, "db-NONE", null)));
    }

    /** A stack's DB instance is checked as the request it makes. */
    @ParameterizedTest
    @EnumSource(Source.class)
    void aStacksRestoreIsCheckedWithWhatItTakesFromItsSource(Source from) {
        String named = named(from);
        refuse(ENGINE, "postgres");
        String reasons = stack(from, named, "ROLLBACK_COMPLETE");
        assertTrue(reasons.contains("is not authorized to perform: rds:RestoreDBInstance"), reasons);
        refuse(ENGINE, "mysql");
        stack(from, named, "CREATE_COMPLETE");
    }

    private String named(Source from) {
        String id = root.describeDBInstances(request -> request.dbInstanceIdentifier(source)).dbInstances().getFirst()
                .dbiResourceId();
        return switch (from) {
            case SNAPSHOT -> snapshot;
            case INSTANCE -> source;
            case RESOURCE_ID -> id;
            case BACKUPS -> root.describeDBInstanceAutomatedBackups(request -> request.dbiResourceId(id))
                    .dbInstanceAutomatedBackups().getFirst().dbInstanceAutomatedBackupsArn();
        };
    }

    private void restore(Source from, String named, String instanceClass) {
        restore(from, named, instanceClass, null);
    }

    private void restore(Source from, String named, String instanceClass, String engine) {
        if (from == Source.SNAPSHOT) {
            limited.restoreDBInstanceFromDBSnapshot(request -> request.dbInstanceIdentifier(target)
                    .dbSnapshotIdentifier(named).dbInstanceClass(instanceClass).engine(engine));
            return;
        }
        limited.restoreDBInstanceToPointInTime(request -> request.targetDBInstanceIdentifier(target)
                .useLatestRestorableTime(true).dbInstanceClass(instanceClass).engine(engine)
                .sourceDBInstanceIdentifier(from == Source.INSTANCE ? named : null)
                .sourceDbiResourceId(from == Source.RESOURCE_ID ? named : null)
                .sourceDBInstanceAutomatedBackupsArn(from == Source.BACKUPS ? named : null));
    }

    /** The reasons of the events of a stack restoring the instance, once it has the status; it is deleted then. */
    private String stack(Source from, String named, String status) {
        return stack(from.member, named, from == Source.SNAPSHOT ? "" : ", \"UseLatestRestorableTime\": true", status);
    }

    private String stack(String member, String named, String time, String status) {
        return stack("DBInstance", "\"DBInstanceIdentifier\": \"%s\", \"%s\": \"%s\"%s".formatted(target, member, named,
                time), status);
    }

    private String stack(String type, String properties, String status) {
        String stack = "restore-stack-" + UUID.randomUUID().toString().substring(0, 8);
        limitedStacks.createStack(request -> request.stackName(stack).templateBody("""
                {"Resources": {"Db": {"Type": "AWS::RDS::%s", "Properties": {%s}}}}""".formatted(type, properties)));
        try {
            CfnStackWaits.awaitStatus(stacks, stack, status);
            return stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .map(event -> String.valueOf(event.resourceStatusReason())).collect(Collectors.joining("\n"));
        } finally {
            CfnStackWaits.deleteStack(stacks, stack);
        }
    }

    /** The user may do all but make an instance or a cluster of another, or reboot one, where the key has the value. */
    private void refuse(String key, String value) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "restores", """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": ["rds:RestoreDBInstance*", "rds:CreateDBInstanceReadReplica",
                   "rds:RebootDBInstance", "rds:RestoreDBCluster*"],
                  "Resource": "*", "Condition": {"StringEquals": {"%s": "%s"}}}]}""".formatted(key, value));
    }

    private void removeTarget() {
        root.deleteDBInstance(request -> request.dbInstanceIdentifier(target).skipFinalSnapshot(true));
    }

    private static void denied(Runnable call) {
        assertEquals("AccessDenied", refusal(call));
    }

    private static String refusal(Runnable call) {
        return assertThrows(RdsException.class, call::run).awsErrorDetails().errorCode();
    }
}
