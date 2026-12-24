package io.floci.aws.services.rds;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.AuthScheme;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBClusterEndpoint;
import software.amazon.awssdk.services.rds.model.DBClusterMember;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DBProxyTarget;
import software.amazon.awssdk.services.rds.model.DBProxyTargetGroup;
import software.amazon.awssdk.services.rds.model.DBSnapshot;
import software.amazon.awssdk.services.rds.model.GlobalClusterMember;
import software.amazon.awssdk.services.rds.model.Tag;
import software.amazon.awssdk.services.rds.model.UserAuthConfig;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;
import software.amazon.awssdk.services.resourcegroupstaggingapi.ResourceGroupsTaggingApiClient;
import software.amazon.awssdk.services.resourcegroupstaggingapi.model.ResourceTagMapping;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * NewDBClusterIdentifier and NewDBInstanceIdentifier rename a cluster or instance of RDS, DocumentDB and Neptune with
 * what names it. The cluster cases for a taken and a free name are the ones AWS's evaluation suite records.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsFamilyRenameIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "246813579031";
    private static final String ARN = "arn:aws:rds:" + REGION + ":" + ACCOUNT + ":";
    private static final Tag TEAM = Tag.builder().key("team").value("data").build();

    private RdsClient rds;

    @BeforeEach
    void openClient() {
        rds = rdsClient(REGION, ACCOUNT);
    }

    @AfterEach
    void cleanUp() {
        rds.describeIntegrations(request -> {}).integrations().forEach(integration ->
                rds.deleteIntegration(request -> request.integrationIdentifier(integration.integrationArn())));
        rds.describeDBProxies(request -> {}).dbProxies().forEach(proxy ->
                rds.deleteDBProxy(request -> request.dbProxyName(proxy.dbProxyName())));
        rds.describeGlobalClusters(request -> {}).globalClusters().forEach(global -> {
            global.globalClusterMembers().forEach(member -> rds.removeFromGlobalCluster(request -> request
                    .globalClusterIdentifier(global.globalClusterIdentifier())
                    .dbClusterIdentifier(member.dbClusterArn())));
            rds.deleteGlobalCluster(request -> request.globalClusterIdentifier(global.globalClusterIdentifier()));
        });
        rds.describeDBInstances(request -> {}).dbInstances().forEach(instance -> rds.deleteDBInstance(request ->
                request.dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        rds.describeDBClusters(request -> {}).dbClusters().forEach(cluster -> rds.deleteDBCluster(request ->
                request.dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
        rds.describeDBSnapshots(request -> {}).dbSnapshots().forEach(snapshot ->
                rds.deleteDBSnapshot(request -> request.dbSnapshotIdentifier(snapshot.dbSnapshotIdentifier())));
        rds.describeDBClusterSnapshots(request -> {}).dbClusterSnapshots().forEach(snapshot ->
                rds.deleteDBClusterSnapshot(request -> request
                        .dbClusterSnapshotIdentifier(snapshot.dbClusterSnapshotIdentifier())));
        rds.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"aurora-postgresql", "docdb", "neptune"})
    void aClusterTakesANewNameWithItsInstancesTagsAndSnapshots(String engine) {
        createCluster("orders", engine);
        createInstance("orders-1", "orders", engine);
        DBCluster before = cluster("orders");
        rds.addTagsToResource(request -> request.resourceName(before.dbClusterArn()).tags(TEAM));
        rds.createDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier("orders-kept")
                .dbClusterIdentifier("orders"));

        DBCluster renamed = renameCluster("orders", "Billing");

        assertEquals("billing", renamed.dbClusterIdentifier());
        assertEquals(ARN + "cluster:billing", renamed.dbClusterArn());
        assertEquals(before.dbClusterResourceId(), renamed.dbClusterResourceId());
        assertEquals(before.dbClusterMembers(), renamed.dbClusterMembers());
        assertEquals(renamed, cluster("billing"));
        assertEquals("billing", instance("orders-1").dbClusterIdentifier());
        assertThat(rds.listTagsForResource(request -> request.resourceName(renamed.dbClusterArn())).tagList(),
                contains(TEAM));
        assertEquals("orders", rds.describeDBClusterSnapshots(request -> request
                .dbClusterSnapshotIdentifier("orders-kept")).dbClusterSnapshots().getFirst().dbClusterIdentifier());
        assertRefused("DBClusterNotFoundFault", "DBCluster orders not found.", () -> cluster("orders"));

        createCluster("orders", engine);
        assertNotEquals(before.dbClusterResourceId(), cluster("orders").dbClusterResourceId());
        assertThat(cluster("orders").dbClusterMembers(), empty());
        assertThat(rds.listTagsForResource(request -> request.resourceName(before.dbClusterArn())).tagList(), empty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aurora-postgresql", "docdb", "neptune"})
    void anInstanceTakesANewNameInItsCluster(String engine) {
        createCluster("orders", engine);
        createInstance("orders-1", "orders", engine);
        createInstance("orders-2", "orders", engine);
        DBInstance before = instance("orders-1");
        rds.addTagsToResource(request -> request.resourceName(before.dbInstanceArn()).tags(TEAM));
        assertEquals("orders-1", writer("orders"));

        DBInstance renamed = renameInstance("orders-1", "Billing-1");

        assertEquals("billing-1", renamed.dbInstanceIdentifier());
        assertEquals(ARN + "db:billing-1", renamed.dbInstanceArn());
        assertEquals(before.dbiResourceId(), renamed.dbiResourceId());
        assertEquals(renamed, instance("billing-1"));
        assertThat(cluster("orders").dbClusterMembers().stream().map(DBClusterMember::dbInstanceIdentifier).toList(),
                contains("billing-1", "orders-2"));
        assertEquals("billing-1", writer("orders"));
        assertThat(rds.listTagsForResource(request -> request.resourceName(renamed.dbInstanceArn())).tagList(),
                contains(TEAM));
        assertRefused("DBInstanceNotFound", "DBInstance orders-1 not found.", () -> instance("orders-1"));

        createInstance("orders-1", "orders", engine);
        assertNotEquals(before.dbiResourceId(), instance("orders-1").dbiResourceId());
    }

    @Test
    void theReplicasSnapshotsAndProxyOfAnInstanceFollowItsNewName() {
        createDatabase("orders");
        rds.createDBInstanceReadReplica(request -> request.dbInstanceIdentifier("orders-copy")
                .sourceDBInstanceIdentifier("orders"));
        rds.createDBSnapshot(request -> request.dbSnapshotIdentifier("orders-kept").dbInstanceIdentifier("orders"));
        createProxy("front");
        rds.registerDBProxyTargets(request -> request.dbProxyName("front").dbInstanceIdentifiers("orders"));

        DBInstance renamed = renameInstance("orders", "billing");

        assertThat(renamed.readReplicaDBInstanceIdentifiers(), contains("orders-copy"));
        assertEquals("billing", instance("orders-copy").readReplicaSourceDBInstanceIdentifier());
        DBSnapshot kept = rds.describeDBSnapshots(request -> request.dbSnapshotIdentifier("orders-kept"))
                .dbSnapshots().getFirst();
        assertEquals(renamed.dbiResourceId(), kept.dbiResourceId());
        assertTarget("billing", renamed.dbInstanceArn());

        DBInstance copy = renameInstance("orders-copy", "billing-copy");

        assertEquals("billing", copy.readReplicaSourceDBInstanceIdentifier());
        assertThat(instance("billing").readReplicaDBInstanceIdentifiers(), contains("billing-copy"));
    }

    @Test
    void theEndpointsGlobalClusterAndProxyOfAClusterFollowItsNewName() {
        createCluster("orders", "aurora-postgresql");
        createInstance("orders-1", "orders", "aurora-postgresql");
        createInstance("orders-2", "orders", "aurora-postgresql");
        rds.createDBClusterEndpoint(request -> request.dbClusterIdentifier("orders")
                .dbClusterEndpointIdentifier("some").endpointType("ANY").staticMembers("orders-1"));
        rds.createDBClusterEndpoint(request -> request.dbClusterIdentifier("orders")
                .dbClusterEndpointIdentifier("others").endpointType("ANY").excludedMembers("orders-1"));
        String ordersArn = cluster("orders").dbClusterArn();
        rds.createGlobalCluster(request -> request.globalClusterIdentifier("world")
                .sourceDBClusterIdentifier(ordersArn));
        createProxy("front");
        rds.registerDBProxyTargets(request -> request.dbProxyName("front").dbClusterIdentifiers("orders"));

        DBCluster renamed = renameCluster("orders", "billing");
        renameInstance("orders-1", "billing-1");

        Map<String, DBClusterEndpoint> endpoints = Map.of("some", customEndpoint("some"),
                "others", customEndpoint("others"));
        assertEquals("billing", endpoints.get("some").dbClusterIdentifier());
        assertThat(endpoints.get("some").staticMembers(), contains("billing-1"));
        assertEquals("billing", endpoints.get("others").dbClusterIdentifier());
        assertThat(endpoints.get("others").excludedMembers(), contains("billing-1"));
        assertThat(rds.describeGlobalClusters(request -> request.globalClusterIdentifier("world")).globalClusters()
                .getFirst().globalClusterMembers().stream().map(GlobalClusterMember::dbClusterArn).toList(),
                contains(renamed.dbClusterArn()));
        assertTarget("billing", renamed.dbClusterArn());
    }

    @Test
    void theTagsOfTheTaggingApiFollowTheNewName() {
        createDatabase("orders");
        createCluster("shop", "neptune");
        String database = instance("orders").dbInstanceArn();
        String graph = cluster("shop").dbClusterArn();
        try (ResourceGroupsTaggingApiClient tagging = AwsTestClients.create(ResourceGroupsTaggingApiClient.builder(),
                ACCOUNT, Region.of(REGION))) {
            tagging.tagResources(request -> request.resourceARNList(database, graph).tags(Map.of("stage", "test")));

            renameInstance("orders", "billing");
            renameCluster("shop", "store");

            assertThat(tagged(tagging, ARN + "db:billing"), contains("test"));
            assertThat(tagged(tagging, ARN + "cluster:store"), contains("test"));
            assertThat(tagged(tagging, database), empty());
            assertThat(tagged(tagging, graph), empty());
        }
    }

    @ParameterizedTest(name = "{1} under a name {0} holds")
    @CsvSource({"aurora-postgresql,aurora-postgresql", "docdb,aurora-postgresql", "aurora-postgresql,docdb",
            "neptune,docdb", "docdb,neptune", "neptune,neptune"})
    void aNameInUseIsRefusedWithNothingOfTheRequestDone(String holder, String engine) {
        createCluster("taken", holder);
        createInstance("taken", "taken", holder);
        createCluster("orders", engine);
        createInstance("orders-1", "orders", engine);
        DBCluster clusterBefore = cluster("orders");
        DBInstance instanceBefore = instance("orders-1");

        assertRefused("DBClusterAlreadyExistsFault",
                "DB Cluster with identifier taken already exists, please pick another identifier.",
                () -> rds.modifyDBCluster(request -> request.dbClusterIdentifier("orders")
                        .newDBClusterIdentifier("Taken").deletionProtection(true).applyImmediately(true)));
        assertRefused("DBInstanceAlreadyExists", "DB instance already exists",
                () -> rds.modifyDBInstance(request -> request.dbInstanceIdentifier("orders-1")
                        .newDBInstanceIdentifier("Taken").dbInstanceClass("db.r5.xlarge").applyImmediately(true)));

        assertEquals(clusterBefore, cluster("orders"));
        assertEquals(instanceBefore, instance("orders-1"));
        assertEquals(holder, cluster("taken").engine());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "1orders|Invalid database cluster identifier:  1orders|Invalid database identifier:  1orders",
            "orders-|''|''", "or--ders|''|''", "or_ders|''|''"})
    void aMalformedNameIsRefused(String name, String clusterMessage, String instanceMessage) {
        createCluster("orders", "aurora-postgresql");
        createInstance("orders-1", "orders", "aurora-postgresql");
        String malformed = "The parameter %s is not a valid identifier. Identifiers must begin with a letter; must"
                + " contain only ASCII letters, digits, and hyphens; and must not end with a hyphen or contain two"
                + " consecutive hyphens.";

        assertRefused("InvalidParameterValue",
                clusterMessage.isEmpty() ? malformed.formatted("NewDBClusterIdentifier") : clusterMessage,
                () -> renameCluster("orders", name));
        assertRefused("InvalidParameterValue",
                instanceMessage.isEmpty() ? malformed.formatted("NewDBInstanceIdentifier") : instanceMessage,
                () -> renameInstance("orders-1", name));

        assertEquals("orders", instance("orders-1").dbClusterIdentifier());
    }

    @Test
    void aNameOf63LettersIsTakenAndOneOf64Refused() {
        createDatabase("orders");
        String longest = "b".repeat(63);

        assertRefused("InvalidParameterValue", "Invalid database identifier:  " + longest + "b",
                () -> renameInstance("orders", longest + "b"));
        assertEquals(longest, renameInstance("orders", longest).dbInstanceIdentifier());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aurora-postgresql", "docdb", "neptune"})
    void theNameItHasChangesNothing(String engine) {
        createCluster("orders", engine);
        createInstance("orders-1", "orders", engine);
        DBCluster cluster = cluster("orders");
        DBInstance instance = instance("orders-1");

        assertEquals(cluster, renameCluster("orders", "Orders"));
        assertEquals(instance, renameInstance("orders-1", "Orders-1"));
    }

    @Test
    void theOtherChangesOfTheRequestAreMadeWithTheRename() {
        createDatabase("orders");

        DBInstance renamed = rds.modifyDBInstance(request -> request.dbInstanceIdentifier("orders")
                .newDBInstanceIdentifier("billing").dbInstanceClass("db.t3.small").applyImmediately(true))
                .dbInstance();

        assertEquals("billing", renamed.dbInstanceIdentifier());
        assertEquals("db.t3.small", renamed.dbInstanceClass());
        assertEquals("db.t3.small", instance("billing").dbInstanceClass());
    }

    @Test
    void aDatabaseWithAnIntegrationKeepsItsName() {
        createCluster("orders", "aurora-postgresql");
        createInstance("orders-1", "orders", "aurora-postgresql");
        try (RedshiftServerlessClient serverless = AwsTestClients.create(RedshiftServerlessClient.builder(), ACCOUNT,
                Region.of(REGION))) {
            String target = serverless.createNamespace(request -> request.namespaceName("orders-warehouse"))
                    .namespace().namespaceArn();
            try {
                rds.createIntegration(request -> request.integrationName("orders-etl")
                        .sourceArn(cluster("orders").dbClusterArn()).targetArn(target)
                        .dataFilter("include: orders.*.*"));

                assertRefused("InvalidDBClusterStateFault",
                        "DB cluster orders has a zero-ETL integration and cannot be renamed.",
                        () -> renameCluster("orders", "billing"));
                assertRefused("InvalidDBInstanceState",
                        "DB instance orders-1 has a zero-ETL integration and cannot be renamed.",
                        () -> renameInstance("orders-1", "billing-1"));
            } finally {
                serverless.deleteNamespace(request -> request.namespaceName("orders-warehouse"));
            }
        }
    }

    private static List<String> tagged(ResourceGroupsTaggingApiClient tagging, String arn) {
        return tagging.getResources(request -> request.resourceARNList(arn)).resourceTagMappingList().stream()
                .map(ResourceTagMapping::tags).flatMap(List::stream).map(tag -> tag.value()).toList();
    }

    private void assertTarget(String name, String arn) {
        List<DBProxyTarget> targets = rds.describeDBProxyTargets(request -> request.dbProxyName("front")).targets();
        assertThat(targets.stream().map(DBProxyTarget::rdsResourceId).toList(), contains(name));
        assertThat(targets.stream().map(DBProxyTarget::targetArn).toList(), contains(arn));
        assertEquals(List.of("default"), rds.describeDBProxyTargetGroups(request -> request.dbProxyName("front"))
                .targetGroups().stream().map(DBProxyTargetGroup::targetGroupName).toList());
    }

    private static void assertRefused(String code, String message, Executable request) {
        AwsServiceException refused = assertThrows(AwsServiceException.class, request);
        assertEquals(code, refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
    }

    private DBCluster renameCluster(String id, String newId) {
        return withoutClock(rds.modifyDBCluster(request -> request.dbClusterIdentifier(id)
                .newDBClusterIdentifier(newId).applyImmediately(true)).dbCluster());
    }

    private DBInstance renameInstance(String id, String newId) {
        return withoutClock(rds.modifyDBInstance(request -> request.dbInstanceIdentifier(id)
                .newDBInstanceIdentifier(newId).applyImmediately(true)).dbInstance());
    }

    private DBCluster cluster(String id) {
        return withoutClock(rds.describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters()
                .getFirst());
    }

    private DBInstance instance(String id) {
        return withoutClock(rds.describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances()
                .getFirst());
    }

    /** Without the time it can be restored to, which goes on with the clock. */
    private static DBCluster withoutClock(DBCluster cluster) {
        return cluster.toBuilder().latestRestorableTime(null).build();
    }

    private static DBInstance withoutClock(DBInstance instance) {
        return instance.toBuilder().latestRestorableTime(null).build();
    }

    private String writer(String cluster) {
        return cluster(cluster).dbClusterMembers().stream().filter(DBClusterMember::isClusterWriter)
                .map(DBClusterMember::dbInstanceIdentifier).findFirst().orElseThrow();
    }

    private DBClusterEndpoint customEndpoint(String id) {
        return rds.describeDBClusterEndpoints(request -> request.dbClusterEndpointIdentifier(id))
                .dbClusterEndpoints().getFirst();
    }

    private void createCluster(String name, String engine) {
        rds.createDBCluster(request -> {
            request.dbClusterIdentifier(name).engine(engine);
            if (!"neptune".equals(engine)) {
                request.masterUsername("dbadmin").masterUserPassword("secret99password");
            }
        });
    }

    private void createInstance(String name, String cluster, String engine) {
        rds.createDBInstance(request -> request.dbInstanceIdentifier(name).dbClusterIdentifier(cluster)
                .engine(engine).dbInstanceClass("db.r5.large"));
    }

    private void createDatabase(String name) {
        rds.createDBInstance(request -> request.dbInstanceIdentifier(name).engine("postgres")
                .dbInstanceClass("db.t3.micro").allocatedStorage(20).backupRetentionPeriod(1)
                .masterUsername("dbadmin").masterUserPassword("secret99password"));
    }

    private void createProxy(String name) {
        rds.createDBProxy(request -> request.dbProxyName(name).engineFamily("POSTGRESQL")
                .roleArn("arn:aws:iam::" + ACCOUNT + ":role/proxy")
                .vpcSubnetIds(Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT),
                        Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT))
                .auth(UserAuthConfig.builder().authScheme(AuthScheme.SECRETS)
                        .secretArn("arn:aws:secretsmanager:" + REGION + ":" + ACCOUNT + ":secret:db-AbCdEf")
                        .build()));
    }
}
