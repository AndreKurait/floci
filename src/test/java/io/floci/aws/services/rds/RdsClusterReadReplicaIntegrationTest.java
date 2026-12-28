package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.ApplyMethod;
import software.amazon.awssdk.services.rds.model.CreateDbClusterRequest;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static io.floci.aws.testing.RdsRequests.deleteClusterWithInstances;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CreateDBCluster with a {@code ReplicationSourceIdentifier}: a DB cluster that is the read replica of an RDS DB
 * instance, or of an Aurora MySQL cluster in another Region, names its source and is named by it, until
 * PromoteReadReplicaDBCluster makes it a cluster of its own.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsClusterReadReplicaIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(741200000000L);

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());
    private RdsClient rds;
    private RdsClient elsewhere;

    @BeforeEach
    void openClients() {
        rds = rdsClient("us-east-1", account);
        elsewhere = rdsClient("us-west-2", account);
    }

    /** What a test leaves keeps its proxy port, which the next class may expect to be free. */
    @AfterEach
    void deleteDatabases() {
        for (RdsClient client : List.of(elsewhere, rds)) {
            client.describeDBClusters().dbClusters().stream()
                    .filter(cluster -> cluster.replicationSourceIdentifier() != null)
                    .forEach(cluster -> client.promoteReadReplicaDBCluster(request ->
                            request.dbClusterIdentifier(cluster.dbClusterIdentifier())));
            client.describeDBInstances().dbInstances().forEach(instance -> client.deleteDBInstance(request ->
                    request.dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
            client.describeDBClusters().dbClusters().forEach(cluster -> client.deleteDBCluster(request ->
                    request.dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
            client.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"postgres,16.3,aurora-postgresql,16.3", "mysql,8.0.42,aurora-mysql,8.0.mysql_aurora.3.08.0"})
    void aClusterReplicatesADbInstanceUntilItIsPromoted(String engine, String version, String clusterEngine,
                                                        String clusterVersion) {
        String source = instance("shop", engine, version, false);

        DBCluster created = rds.createDBCluster(replica("shop-aurora", source, clusterEngine, clusterVersion))
                .dbCluster();

        assertEquals(source, created.replicationSourceIdentifier());
        assertEquals("shopadmin", created.masterUsername());
        assertEquals("shopdata", created.databaseName());
        assertEquals(List.of("shop-aurora"), describedInstance("shop").readReplicaDBClusterIdentifiers());
        refused("InvalidDBInstanceState", "has an Aurora read replica already", () -> rds.createDBCluster(
                replica("second", source, clusterEngine, clusterVersion)));
        refused("InvalidDBInstanceState", "cannot be stopped", () -> rds.stopDBInstance(request ->
                request.dbInstanceIdentifier("shop")));

        assertNull(rds.promoteReadReplicaDBCluster(request -> request.dbClusterIdentifier("shop-aurora")).dbCluster()
                .replicationSourceIdentifier());
        assertNull(cluster(rds, "shop-aurora").replicationSourceIdentifier());
        assertEquals(List.of(), describedInstance("shop").readReplicaDBClusterIdentifiers());
        refused("InvalidDBClusterStateFault", "You cannot promote a DB cluster that is not a read replica.",
                () -> rds.promoteReadReplicaDBCluster(request -> request.dbClusterIdentifier("shop-aurora")));
    }

    @Test
    void anAuroraMysqlClusterNeedsAWriterAndABinaryLogForAReplicaInAnotherRegion() {
        String source = rds.createDBCluster(request -> request.dbClusterIdentifier("orders").engine("aurora-mysql")
                .masterUsername("shopadmin").masterUserPassword("password123")).dbCluster().dbClusterArn();
        Executable create = () -> elsewhere.createDBCluster(replica("orders-west", source, "aurora-mysql", null));
        refused("InvalidDBClusterStateFault", "doesn't have a writer instance", create);

        member(rds, "orders", "orders-1");
        refused("InvalidDBClusterStateFault", "doesn't have binlogs enabled", create);
        assertEquals(List.of(), elsewhere.describeDBClusters().dbClusters());

        logBinary("orders");
        String replica = elsewhere.createDBCluster(replica("orders-west", source, "aurora-mysql", null)).dbCluster()
                .dbClusterArn();
        assertEquals(source, cluster(elsewhere, "orders-west").replicationSourceIdentifier());
        assertEquals(List.of(replica), cluster(rds, "orders").readReplicaIdentifiers());
        refused("InvalidDBClusterStateFault", "cross-Region read replica", () -> rds.stopDBCluster(request ->
                request.dbClusterIdentifier("orders")));

        member(elsewhere, "orders-west", "west-1");
        Executable deleteLast = () -> elsewhere.deleteDBInstance(request -> request.dbInstanceIdentifier("west-1")
                .skipFinalSnapshot(true));
        refused("InvalidDBClusterStateFault", "Cannot delete the last instance of the read replica DB cluster",
                deleteLast);
        deleteClusterWithInstances(account, "us-west-2", "orders-west", null, "true").statusCode(400)
                .body(containsString("Cannot delete the last instance of the read replica DB cluster"));
        deleteClusterWithInstances(account, "us-east-1", "orders", null, "true").statusCode(400)
                .body(containsString("is the source of a read replica DB cluster"));
        assertEquals(1, cluster(elsewhere, "orders-west").dbClusterMembers().size());
        assertEquals(1, cluster(rds, "orders").dbClusterMembers().size());
        elsewhere.promoteReadReplicaDBCluster(request -> request.dbClusterIdentifier("orders-west"));
        assertEquals(List.of(), cluster(rds, "orders").readReplicaIdentifiers());
        elsewhere.deleteDBInstance(request -> request.dbInstanceIdentifier("west-1").skipFinalSnapshot(true));
        assertEquals(List.of(), cluster(elsewhere, "orders-west").dbClusterMembers());
    }

    @Test
    void aReplicaFollowsTheNameOfItsSourceAndOutlivesIt() {
        String source = instance("shop", "postgres", "16.3", false);
        rds.createDBCluster(replica("shop-aurora", source, "aurora-postgresql", "16.3"));

        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("shop").newDBInstanceIdentifier("store")
                .applyImmediately(true));
        String renamed = describedInstance("store").dbInstanceArn();
        assertEquals(renamed, cluster(rds, "shop-aurora").replicationSourceIdentifier());

        rds.modifyDBCluster(request -> request.dbClusterIdentifier("shop-aurora")
                .newDBClusterIdentifier("store-aurora").applyImmediately(true));
        assertEquals(List.of("store-aurora"), describedInstance("store").readReplicaDBClusterIdentifiers());

        rds.deleteDBInstance(request -> request.dbInstanceIdentifier("store").skipFinalSnapshot(true));
        assertNull(cluster(rds, "store-aurora").replicationSourceIdentifier());
    }

    @Test
    void anEncryptedSourceHasEncryptedReplicasOnly() {
        String source = instance("shop", "postgres", "16.3", true);
        CreateDbClusterRequest plain = replica("shop-aurora", source, "aurora-postgresql", "16.3");
        refused("InvalidParameterCombination", "Migrating an encrypted instance to an unencrypted cluster is not "
                + "supported", () -> rds.createDBCluster(plain));

        DBCluster encrypted = rds.createDBCluster(plain.toBuilder().storageEncrypted(true).build()).dbCluster();

        assertTrue(encrypted.storageEncrypted());
        assertEquals(describedInstance("shop").kmsKeyId(), encrypted.kmsKeyId());
    }

    @Test
    void whatTheSourceDecidesOrCannotGiveIsRefused() {
        String source = instance("shop", "postgres", "16.3", false);
        String combination = "InvalidParameterCombination";
        refusedReplica(source, combination, "Cannot specify user name", request -> request.masterUsername("other"));
        refusedReplica(source, combination, "Cannot specify user name",
                request -> request.masterUserPassword("password456"));
        refusedReplica(source, combination, "Cannot specify database name", request -> request.databaseName("other"));
        refusedReplica(source, combination, "GlobalClusterIdentifier",
                request -> request.globalClusterIdentifier("world"));
        refusedReplica(source, combination, "can't be a read replica of engine postgres",
                request -> request.engine("aurora-mysql").engineVersion(null));
        refusedReplica(source, combination, "can't be a read replica of engine version 16.3",
                request -> request.engineVersion("15.12"));
        refusedReplica(source, combination, "can't be a read replica of engine version 16.3",
                request -> request.engineVersion("17.4"));
        refusedReplica("shop", "InvalidParameterValue", "Amazon Resource Name", request -> { });
        refusedReplica(source + "-gone", "DBInstanceNotFound", "not found", request -> { });
        refusedReplica(source.replace("us-east-1", ""), "DBInstanceNotFound", "not found", request -> { });
        refusedReplica(source.replace(":db:shop", ":cluster:gone"), "DBClusterNotFoundFault", "not found",
                request -> { });

        rds.createDBCluster(request -> request.dbClusterIdentifier("pool").engine("aurora-postgresql")
                .masterUsername("shopadmin").masterUserPassword("password123"));
        String member = rds.createDBInstance(request -> request.dbInstanceIdentifier("pool-1")
                .dbClusterIdentifier("pool").engine("aurora-postgresql").dbInstanceClass("db.r6g.large"))
                .dbInstance().dbInstanceArn();
        refusedReplica(member, combination,
                "Cannot create a read replica for a DB Instance that belongs to a DB Cluster", request -> { });

        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("shop").backupRetentionPeriod(0)
                .applyImmediately(true));
        refusedReplica(source, "InvalidDBInstanceState", "Automated backups are not enabled", request -> { });
        assertEquals(1, rds.describeDBClusters().dbClusters().size());
    }

    private void refusedReplica(String source, String code, String message,
                                Consumer<CreateDbClusterRequest.Builder> change) {
        CreateDbClusterRequest.Builder request = replica("shop-aurora", source, "aurora-postgresql", "16.3")
                .toBuilder();
        change.accept(request);
        refused(code, message, () -> rds.createDBCluster(request.build()));
    }

    private static void refused(String code, String message, Executable call) {
        RdsException refusal = assertThrows(RdsException.class, call);
        assertEquals(code, refusal.awsErrorDetails().errorCode());
        assertTrue(refusal.awsErrorDetails().errorMessage().contains(message), refusal.getMessage());
    }

    private static CreateDbClusterRequest replica(String id, String source, String engine, String version) {
        return CreateDbClusterRequest.builder().dbClusterIdentifier(id).replicationSourceIdentifier(source)
                .engine(engine).engineVersion(version).build();
    }

    private String instance(String id, String engine, String version, boolean encrypted) {
        return rds.createDBInstance(request -> request.dbInstanceIdentifier(id).engine(engine).engineVersion(version)
                .dbInstanceClass("db.m6g.large").allocatedStorage(20).masterUsername("shopadmin")
                .masterUserPassword("password123").dbName("shopdata").storageEncrypted(encrypted))
                .dbInstance().dbInstanceArn();
    }

    private static void member(RdsClient client, String cluster, String id) {
        client.createDBInstance(request -> request.dbInstanceIdentifier(id).dbClusterIdentifier(cluster)
                .engine("aurora-mysql").dbInstanceClass("db.r6g.large"));
    }

    private void logBinary(String cluster) {
        rds.createDBClusterParameterGroup(request -> request.dbClusterParameterGroupName("binary-log")
                .dbParameterGroupFamily("aurora-mysql8.0").description("binary log"));
        rds.modifyDBClusterParameterGroup(request -> request.dbClusterParameterGroupName("binary-log")
                .parameters(parameter -> parameter.parameterName("binlog_format").parameterValue("ROW")
                        .applyMethod(ApplyMethod.PENDING_REBOOT)));
        rds.modifyDBCluster(request -> request.dbClusterIdentifier(cluster).applyImmediately(true)
                .dbClusterParameterGroupName("binary-log"));
    }

    private DBInstance describedInstance(String id) {
        return rds.describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }

    private static DBCluster cluster(RdsClient client, String id) {
        return client.describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }
}
