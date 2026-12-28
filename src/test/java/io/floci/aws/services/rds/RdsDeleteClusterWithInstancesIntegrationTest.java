package io.floci.aws.services.rds;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.AuthScheme;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBClusterMember;
import software.amazon.awssdk.services.rds.model.DBClusterSnapshot;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.testing.RdsRequests.deleteClusterWithInstances;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DeleteDBCluster with {@code DeleteDBInstances} deletes an Aurora cluster and every DB instance in it, or, if it
 * cannot delete one of them, nothing at all.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsDeleteClusterWithInstancesIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(742400000000L);

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());
    private RdsClient rds;

    @BeforeEach
    void openClient() {
        rds = rdsClient("us-east-1", account);
    }

    /** What a test leaves keeps its proxy port, which the next class may expect to be free. */
    @AfterEach
    void deleteDatabases() {
        rds.describeDBInstances().dbInstances().forEach(instance -> rds.deleteDBInstance(request ->
                request.dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        rds.describeDBClusters().dbClusters().forEach(cluster -> rds.deleteDBCluster(request ->
                request.dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
        rds.close();
    }

    @Test
    void aClusterIsDeletedWithEveryInstanceInItAfterItsFinalSnapshot() {
        createCluster("shop", "aurora-postgresql", "shop-1", "shop-2");
        createCluster("other", "aurora-postgresql", "other-1");

        refused("InvalidDBClusterStateFault", "still has DB instances", null);
        refused("InvalidDBClusterStateFault", "still has DB instances", "false");
        refused("InvalidParameterValue", "DeleteDBInstances must be true or false", "yes");
        assertComplete("shop-1", "shop-2");

        deleteClusterWithInstances(account, "us-east-1", "shop", "shop-last", "true").statusCode(200);

        assertEquals(List.of("other"), rds.describeDBClusters().dbClusters().stream()
                .map(DBCluster::dbClusterIdentifier).toList());
        assertEquals(List.of("other-1"), rds.describeDBInstances().dbInstances().stream()
                .map(DBInstance::dbInstanceIdentifier).toList());
        assertEquals(List.of("shop-last"), rds.describeDBClusterSnapshots().dbClusterSnapshots().stream()
                .map(DBClusterSnapshot::dbClusterSnapshotIdentifier).toList());
    }

    /**
     * "If the DB cluster doesn't contain any DB instances, RDS deletes the DB cluster the same way as when you don't
     * specify this parameter."
     */
    @Test
    void aClusterWithoutInstancesIsDeletedAsWithoutTheParameter() {
        createCluster("shop", "mysql");

        deleteClusterWithInstances(account, "us-east-1", "shop", null, "true").statusCode(200);

        assertEquals(List.of(), rds.describeDBClusters().dbClusters());
    }

    /** "If RDS can't delete a DB instance in the DB cluster, the request fails and RDS doesn't delete ... any". */
    @Test
    void oneInstanceThatCannotBeDeletedKeepsThemAll() {
        createCluster("shop", "aurora-postgresql", "shop-1", "shop-2");
        rds.createDBProxy(request -> request.dbProxyName("front").engineFamily("POSTGRESQL")
                .roleArn("arn:aws:iam::" + account + ":role/proxy")
                .vpcSubnetIds(Ec2Service.defaultSubnetId("us-east-1", "a", account),
                        Ec2Service.defaultSubnetId("us-east-1", "b", account))
                .auth(auth -> auth.authScheme(AuthScheme.SECRETS).secretArn("arn:aws:secretsmanager:us-east-1:"
                        + account + ":secret:db-AbCdEf")));
        try {
            rds.registerDBProxyTargets(request -> request.dbProxyName("front").dbInstanceIdentifiers("shop-2"));

            refused("InvalidDBInstanceState", "shop-2 is registered with a DB proxy", "true");
        } finally {
            rds.deleteDBProxy(request -> request.dbProxyName("front"));
        }
        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("shop-2").deletionProtection(true)
                .applyImmediately(true));

        refused("InvalidParameterCombination", "Cannot delete protected DB Instance", "true");

        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("shop-2").deletionProtection(false)
                .applyImmediately(true));
        assertComplete("shop-1", "shop-2");
    }

    @Test
    void aClusterThatIsProtectedOrInAGlobalClusterOrHasAnIntegrationKeepsItsInstances() {
        createCluster("shop", "aurora-postgresql", "shop-1");
        String arn = rds.describeDBClusters().dbClusters().getFirst().dbClusterArn();
        rds.modifyDBCluster(request -> request.dbClusterIdentifier("shop").deletionProtection(true));
        refused("InvalidParameterCombination", "Cannot delete protected Cluster", "true");
        rds.modifyDBCluster(request -> request.dbClusterIdentifier("shop").deletionProtection(false));

        String global = "world-" + account;
        rds.createGlobalCluster(request -> request.globalClusterIdentifier(global).sourceDBClusterIdentifier(arn));
        refused("InvalidDBClusterStateFault", "is a member of global cluster " + global, "true");
        rds.removeFromGlobalCluster(request -> request.globalClusterIdentifier(global).dbClusterIdentifier(arn));
        rds.deleteGlobalCluster(request -> request.globalClusterIdentifier(global));

        try (RedshiftServerlessClient serverless = AwsTestClients.create(RedshiftServerlessClient.builder(), account,
                Region.US_EAST_1)) {
            String target = serverless.createNamespace(request -> request.namespaceName("shop-warehouse"))
                    .namespace().namespaceArn();
            try {
                String integration = rds.createIntegration(request -> request.integrationName("shop-etl")
                        .sourceArn(arn).targetArn(target).dataFilter("include: shop.*.*")).integrationArn();
                refused("InvalidDBClusterStateFault", "has a zero-ETL integration", "true");
                rds.deleteIntegration(request -> request.integrationIdentifier(integration));
            } finally {
                serverless.deleteNamespace(request -> request.namespaceName("shop-warehouse"));
            }
        }
        assertComplete("shop-1");
    }

    /** Nothing of the cluster changed: it is available with its instances, and has no snapshot. */
    private void assertComplete(String... instances) {
        DBCluster cluster = rds.describeDBClusters(request -> request.dbClusterIdentifier("shop")).dbClusters()
                .getFirst();
        assertEquals("available", cluster.status());
        assertEquals(List.of(instances), cluster.dbClusterMembers().stream()
                .map(DBClusterMember::dbInstanceIdentifier).toList());
        for (String instance : instances) {
            assertEquals("available", rds.describeDBInstances(request -> request.dbInstanceIdentifier(instance))
                    .dbInstances().getFirst().dbInstanceStatus());
        }
        assertEquals(List.of(), rds.describeDBClusterSnapshots().dbClusterSnapshots());
    }

    private void refused(String code, String message, String withInstances) {
        deleteClusterWithInstances(account, "us-east-1", "shop", "shop-last", withInstances).statusCode(400)
                .body(containsString("<Code>" + code + "</Code>"), containsString(message));
    }

    private void createCluster(String id, String engine, String... instances) {
        rds.createDBCluster(request -> request.dbClusterIdentifier(id).engine(engine)
                .masterUsername("shopadmin").masterUserPassword("password123"));
        for (String instance : instances) {
            rds.createDBInstance(request -> request.dbInstanceIdentifier(instance).dbClusterIdentifier(id)
                    .engine(engine).dbInstanceClass("db.r6g.large"));
        }
    }
}
