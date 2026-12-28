package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.CreateDbClusterRequest;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.ModifyDbClusterRequest;
import software.amazon.awssdk.services.rds.model.RdsException;
import software.amazon.awssdk.services.rds.model.VpcSecurityGroupMembership;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static io.floci.aws.testing.RdsRequests.rds;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Aurora PostgreSQL DB clusters without VPC networking: one that CreateDBCluster makes with
 * {@code WithExpressConfiguration}, together with its writer, or with {@code EnableInternetAccessGateway}, and one
 * that ModifyDBCluster moves out of a VPC or into one.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsExpressClusterIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(741300000000L);
    private static final String ENGINE = "aurora-postgresql";
    private static final String IAM = "iam-db-auth";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());
    private RdsClient rds;
    private Ec2Client ec2;

    @BeforeEach
    void openClients() {
        rds = rdsClient("us-east-1", account);
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }

    /** What a test leaves keeps its proxy port, which the next class may expect to be free. */
    @AfterEach
    void deleteDatabases() {
        rds.describeGlobalClusters().globalClusters().forEach(global -> {
            global.globalClusterMembers().forEach(member -> rds.removeFromGlobalCluster(request -> request
                    .globalClusterIdentifier(global.globalClusterIdentifier())
                    .dbClusterIdentifier(member.dbClusterArn())));
            rds.deleteGlobalCluster(request -> request.globalClusterIdentifier(global.globalClusterIdentifier()));
        });
        rds.describeDBInstances().dbInstances().forEach(instance -> rds.deleteDBInstance(request ->
                request.dbInstanceIdentifier(instance.dbInstanceIdentifier()).skipFinalSnapshot(true)));
        rds.describeDBClusters().dbClusters().forEach(cluster -> rds.deleteDBCluster(request ->
                request.dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
        rds.close();
        ec2.close();
    }

    @Test
    void anExpressClusterComesWithItsWriterAndWithoutAVpc() {
        DBCluster created = create("shop", request -> request.withExpressConfiguration(true));

        assertEquals("postgres", created.masterUsername());
        for (DBCluster cluster : List.of(created, described("shop"))) {
            assertOnGateway(cluster);
            assertTrue(cluster.iamDatabaseAuthenticationEnabled());
            assertTrue(cluster.storageEncrypted());
            assertEquals("postgres", cluster.databaseName());
            assertEquals(1, cluster.dbClusterMembers().size());
            assertTrue(cluster.dbClusterMembers().getFirst().isClusterWriter());
        }
        DBInstance writer = instance("shop-instance-1");
        assertEquals("db.serverless", writer.dbInstanceClass());
        assertEquals("shop", writer.dbClusterIdentifier());
        assertNull(writer.dbSubnetGroup());
        assertEquals(List.of(), writer.vpcSecurityGroups());
        assertFalse(writer.publiclyAccessible());
        assertTrue(writer.iamDatabaseAuthenticationEnabled());
    }

    @Test
    void anExpressClusterMayBeInAVpc() {
        DBCluster created = create("shop", request -> request.withExpressConfiguration(true)
                .enableVPCNetworking(true).enableInternetAccessGateway(false));

        assertInVpc(created);
        assertTrue(created.iamDatabaseAuthenticationEnabled());
        assertEquals("postgres", created.masterUsername());
        assertEquals("default", instance("shop-instance-1").dbSubnetGroup().dbSubnetGroupName());
    }

    @Test
    void aClusterIsInAVpcUnlessItsRequestSaysOtherwise() {
        assertInVpc(create("shop", request -> request.masterUsername("dbadmin").masterUserPassword("password123")));
        assertEquals(List.of(), described("shop").dbClusterMembers());
        DBCluster mysql = rds.createDBCluster(request -> request.dbClusterIdentifier("mysql").engine("aurora-mysql")
                .masterUsername("dbadmin").masterUserPassword("password123")).dbCluster();
        assertTrue(mysql.vpcNetworkingEnabled());
        assertNull(mysql.internetAccessGatewayEnabled());

        DBCluster gateway = create("gateway", this::signingInWithIam);
        assertOnGateway(gateway);
        assertEquals("dbadmin", gateway.masterUsername());
        assertEquals(List.of(), gateway.dbClusterMembers());
        rds.createDBInstance(request -> request.dbInstanceIdentifier("reader").dbClusterIdentifier("gateway")
                .engine(ENGINE).dbInstanceClass("db.r6g.large").publiclyAccessible(true));
        assertNull(instance("reader").dbSubnetGroup());
        assertFalse(instance("reader").publiclyAccessible());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "WithExpressConfiguration=true&Engine=aurora-mysql",
            "WithExpressConfiguration=true&EngineVersion=16.3",
            "WithExpressConfiguration=true&MasterUserPassword=password123",
            "WithExpressConfiguration=true&ManageMasterUserPassword=true",
            "WithExpressConfiguration=true&StorageEncrypted=false",
            "WithExpressConfiguration=true&EnableIAMDatabaseAuthentication=false",
            "WithExpressConfiguration=true&Port=5433",
            "WithExpressConfiguration=true&DBSubnetGroupName=default",
            "WithExpressConfiguration=true&EnableInternetAccessGateway=false",
            "WithExpressConfiguration=true&EnableVPCNetworking=true",
            "WithExpressConfiguration=true&GlobalClusterIdentifier=world",
            "EnableInternetAccessGateway=true&MasterUsername=dbadmin&MasterUserPassword=password123",
            "EnableVPCNetworking=false&MasterUsername=dbadmin&MasterUserPassword=password123",
            "EnableVPCNetworking=false&EnableInternetAccessGateway=true&MasterUsername=dbadmin"
                    + "&EnableIAMDatabaseAuthentication=true",
            "EnableVPCNetworking=false&EnableInternetAccessGateway=true&MasterUsername=dbadmin"
                    + "&MasterUserAuthenticationType=iam-db-auth",
            "EnableVPCNetworking=false&EnableInternetAccessGateway=true&MasterUsername=dbadmin"
                    + "&MasterUserAuthenticationType=iam-db-auth&EnableIAMDatabaseAuthentication=true"
                    + "&VpcSecurityGroupIds.VpcSecurityGroupId.1=sg-1",
            "EnableVPCNetworking=false&EnableInternetAccessGateway=true&Engine=aurora-mysql&MasterUsername=dbadmin"
                    + "&MasterUserPassword=password123"})
    void whatDoesNotGoTogetherCreatesNothing(String members) {
        RequestSpecification request = send("CreateDBCluster", members).formParam("DBClusterIdentifier", "shop");
        if (!members.contains("Engine=")) {
            request.formParam("Engine", ENGINE);
        }

        request.post("/").then().statusCode(400).body(containsString("<Code>InvalidParameterCombination</Code>"));

        assertThrows(DbClusterNotFoundException.class, () -> described("shop"));
        assertEquals(List.of(), rds.describeDBInstances().dbInstances());
    }

    @Test
    void aFlagIsTrueOrFalse() {
        send("CreateDBCluster", "WithExpressConfiguration=yes&Engine=aurora-postgresql")
                .formParam("DBClusterIdentifier", "shop").post("/").then().statusCode(400)
                .body(containsString("<Code>InvalidParameterValue</Code>"));
    }

    @Test
    void anExpressClusterWhoseWriterHasNoFreeNameIsNotCreated() {
        create("other", request -> request.masterUsername("dbadmin").masterUserPassword("password123"));
        rds.createDBInstance(request -> request.dbInstanceIdentifier("shop-instance-1").dbClusterIdentifier("other")
                .engine(ENGINE).dbInstanceClass("db.r6g.large"));

        refused("DBInstanceAlreadyExists", "shop-instance-1", () -> create("shop", request ->
                request.withExpressConfiguration(true)));

        assertThrows(DbClusterNotFoundException.class, () -> described("shop"));
    }

    @Test
    void aClusterMovesIntoAVpcAndOutOfIt() {
        create("shop", request -> request.withExpressConfiguration(true));
        String vpcId = subnetGroup("private");
        String group = ec2.createSecurityGroup(request -> request.vpcId(vpcId).groupName("database")
                .description("database")).groupId();

        DBCluster moved = modify("shop", request -> request.enableVPCNetworking(true)
                .enableInternetAccessGateway(false).dbSubnetGroupName("private").vpcSecurityGroupIds(group));

        for (DBCluster cluster : List.of(moved, described("shop"))) {
            assertTrue(cluster.vpcNetworkingEnabled());
            assertFalse(cluster.internetAccessGatewayEnabled());
            assertEquals("private", cluster.dbSubnetGroup());
            assertEquals(List.of(group), groups(cluster));
            assertEquals("IPV4", cluster.networkType());
        }
        assertEquals("private", instance("shop-instance-1").dbSubnetGroup().dbSubnetGroupName());
        assertEquals(vpcId, instance("shop-instance-1").dbSubnetGroup().vpcId());

        subnetGroup("elsewhere");
        assertEquals("elsewhere", modify("shop", request -> request.dbSubnetGroupName("elsewhere")).dbSubnetGroup());

        assertOnGateway(modify("shop", request -> request.enableVPCNetworking(false)
                .enableInternetAccessGateway(true)));
        assertOnGateway(described("shop"));
        assertNull(instance("shop-instance-1").dbSubnetGroup());
    }

    @Test
    void aClusterGetsWhatSignsInWithIamInTheRequestThatMovesItOut() {
        create("shop", request -> request.masterUsername("dbadmin").manageMasterUserPassword(true));

        refused("InvalidParameterCombination", "ManageMasterUserPassword", () -> modify("shop", this::toGateway));
        refused("InvalidParameterCombination", "IAM database authentication", () -> modify("shop", request ->
                toGateway(request.manageMasterUserPassword(false))));
        refused("InvalidParameterCombination", "MasterUserAuthenticationType", () -> modify("shop", request ->
                toGateway(request.manageMasterUserPassword(false).enableIAMDatabaseAuthentication(true)
                        .applyImmediately(true))));
        refused("InvalidParameterCombination", "ApplyImmediately", () -> modify("shop", request ->
                toGateway(request.manageMasterUserPassword(false).enableIAMDatabaseAuthentication(true)
                        .masterUserAuthenticationType(IAM))));
        assertInVpc(described("shop"));
        assertNotNull(described("shop").masterUserSecret());
        assertFalse(described("shop").iamDatabaseAuthenticationEnabled());

        DBCluster moved = modify("shop", request -> toGateway(request.manageMasterUserPassword(false)
                .enableIAMDatabaseAuthentication(true).masterUserAuthenticationType(IAM).applyImmediately(true)));

        assertOnGateway(moved);
        assertNull(moved.masterUserSecret());
        assertTrue(moved.iamDatabaseAuthenticationEnabled());
        for (Consumer<ModifyDbClusterRequest.Builder> change : List.<Consumer<ModifyDbClusterRequest.Builder>>of(
                request -> request.enableIAMDatabaseAuthentication(false),
                request -> request.masterUserAuthenticationType("password"),
                request -> request.masterUserPassword("password456"),
                request -> request.manageMasterUserPassword(true),
                request -> request.networkType("DUAL"))) {
            assertEquals("InvalidParameterCombination", assertThrows(RdsException.class, () -> modify("shop", change))
                    .awsErrorDetails().errorCode());
        }
    }

    @ParameterizedTest
    @CsvSource({"EnableVPCNetworking,true,EnableInternetAccessGateway,true",
            "EnableVPCNetworking,false,EnableInternetAccessGateway,false",
            "EnableInternetAccessGateway,true,DeletionProtection,false",
            "EnableVPCNetworking,false,DeletionProtection,false"})
    void aClusterHasOneOfTheTwo(String flag, String value, String other, String otherValue) {
        create("shop", request -> request.masterUsername("dbadmin").masterUserPassword("password123"));

        send("ModifyDBCluster", flag + "=" + value + "&" + other + "=" + otherValue)
                .formParam("DBClusterIdentifier", "shop").post("/").then().statusCode(400)
                .body(containsString("<Code>InvalidParameterCombination</Code>"));

        assertInVpc(described("shop"));
    }

    @Test
    void aClusterWithWhatNeedsAVpcStaysInIt() {
        create("shop", this::inVpcSigningInWithIam);
        rds.createDBInstance(request -> request.dbInstanceIdentifier("shop-1").dbClusterIdentifier("shop")
                .engine(ENGINE).dbInstanceClass("db.r6g.large").publiclyAccessible(true));
        refused("InvalidDBClusterStateFault", "publicly accessible", () -> modify("shop", this::toGateway));
        rds.modifyDBInstance(request -> request.dbInstanceIdentifier("shop-1").publiclyAccessible(false)
                .applyImmediately(true));

        rds.createGlobalCluster(request -> request.globalClusterIdentifier("world")
                .sourceDBClusterIdentifier(described("shop").dbClusterArn()));
        refused("InvalidDBClusterStateFault", "global cluster", () -> modify("shop", this::toGateway));
        assertInVpc(described("shop"));

        rds.removeFromGlobalCluster(request -> request.globalClusterIdentifier("world")
                .dbClusterIdentifier(described("shop").dbClusterArn()));
        assertOnGateway(modify("shop", this::toGateway));
        String arn = described("shop").dbClusterArn();
        refused("InvalidDBClusterStateFault", "doesn't use VPC networking", () -> rds.createGlobalCluster(request ->
                request.globalClusterIdentifier("second").sourceDBClusterIdentifier(arn)));
        refused("InvalidDBClusterStateFault", "doesn't use VPC networking", () -> rds.createIntegration(request ->
                request.integrationName("analytics").sourceArn(arn).targetArn(
                        "arn:aws:redshift-serverless:us-east-1:" + account + ":namespace/analytics")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRestoredClusterIsInAVpcUnlessTheRequestSaysOtherwise(boolean pointInTime) {
        create("shop", request -> request.withExpressConfiguration(true));
        rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier("shop")
                .dbClusterSnapshotIdentifier("nightly"));

        DBCluster inVpc = pointInTime
                ? rds.restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier("copy")
                        .sourceDBClusterIdentifier("shop").useLatestRestorableTime(true)).dbCluster()
                : rds.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("copy").engine(ENGINE)
                        .snapshotIdentifier("nightly")).dbCluster();
        assertInVpc(inVpc);
        assertEquals(List.of(), described("copy").dbClusterMembers());

        DBCluster onGateway = pointInTime
                ? rds.restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier("second")
                        .sourceDBClusterIdentifier("shop").useLatestRestorableTime(true).enableVPCNetworking(false)
                        .enableInternetAccessGateway(true).enableIAMDatabaseAuthentication(true)).dbCluster()
                : rds.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("second").engine(ENGINE)
                        .snapshotIdentifier("nightly").enableVPCNetworking(false).enableInternetAccessGateway(true)
                        .enableIAMDatabaseAuthentication(true)).dbCluster();
        assertOnGateway(onGateway);

        refused("InvalidParameterCombination", "EnableIAMDatabaseAuthentication", () ->
                rds.restoreDBClusterToPointInTime(request -> request.dbClusterIdentifier("third")
                        .sourceDBClusterIdentifier("shop").useLatestRestorableTime(true).enableVPCNetworking(false)
                        .enableInternetAccessGateway(true)));
        assertThrows(DbClusterNotFoundException.class, () -> described("third"));
    }

    private DBCluster create(String id, Consumer<CreateDbClusterRequest.Builder> settings) {
        return rds.createDBCluster(request -> settings.accept(request.dbClusterIdentifier(id).engine(ENGINE)))
                .dbCluster();
    }

    private void inVpcSigningInWithIam(CreateDbClusterRequest.Builder request) {
        request.masterUsername("dbadmin").enableIAMDatabaseAuthentication(true).masterUserAuthenticationType(IAM);
    }

    private void signingInWithIam(CreateDbClusterRequest.Builder request) {
        inVpcSigningInWithIam(request.enableVPCNetworking(false).enableInternetAccessGateway(true));
    }

    private void toGateway(ModifyDbClusterRequest.Builder request) {
        request.enableVPCNetworking(false).enableInternetAccessGateway(true);
    }

    private DBCluster modify(String id, Consumer<ModifyDbClusterRequest.Builder> change) {
        return rds.modifyDBCluster(request -> change.accept(request.dbClusterIdentifier(id))).dbCluster();
    }

    private DBCluster described(String id) {
        return rds.describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }

    private DBInstance instance(String id) {
        return rds.describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }

    private RequestSpecification send(String action, String members) {
        RequestSpecification request = rds(action, account);
        for (String member : members.split("&")) {
            request.formParam(member.substring(0, member.indexOf('=')), member.substring(member.indexOf('=') + 1));
        }
        return request;
    }

    /** A DB subnet group in a VPC of its own; returns the VPC. */
    private String subnetGroup(String name) {
        String vpcId = ec2.createVpc(request -> request.cidrBlock("10.63.0.0/16")).vpc().vpcId();
        List<String> subnets = Stream.of("a", "b", "c", "d", "e", "f").map(zone -> ec2.createSubnet(request -> request
                .vpcId(vpcId).availabilityZone("us-east-1" + zone)
                .cidrBlock("10.63." + (zone.charAt(0) - 'a') + ".0/24")).subnet().subnetId()).toList();
        rds.createDBSubnetGroup(request -> request.dbSubnetGroupName(name).dbSubnetGroupDescription(name)
                .subnetIds(subnets));
        return vpcId;
    }

    private static void assertOnGateway(DBCluster cluster) {
        assertFalse(cluster.vpcNetworkingEnabled());
        assertTrue(cluster.internetAccessGatewayEnabled());
        assertNull(cluster.dbSubnetGroup());
        assertEquals(List.of(), groups(cluster));
        assertNull(cluster.networkType());
    }

    private static void assertInVpc(DBCluster cluster) {
        assertTrue(cluster.vpcNetworkingEnabled());
        assertFalse(cluster.internetAccessGatewayEnabled());
        assertEquals("default", cluster.dbSubnetGroup());
    }

    private static List<String> groups(DBCluster cluster) {
        return cluster.vpcSecurityGroups().stream().map(VpcSecurityGroupMembership::vpcSecurityGroupId).toList();
    }

    private static void refused(String code, String reason, Executable request) {
        RdsException refusal = assertThrows(RdsException.class, request);
        assertEquals(code, refusal.awsErrorDetails().errorCode());
        assertTrue(refusal.getMessage().contains(reason), refusal.getMessage());
    }
}
