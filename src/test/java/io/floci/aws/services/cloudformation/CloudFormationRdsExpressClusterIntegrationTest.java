package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.DBInstance;

import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code WithExpressConfiguration}, {@code EnableVPCNetworking} and {@code EnableInternetAccessGateway} of
 * {@code AWS::RDS::DBCluster}: a cluster made with its writer, which goes with it, and one that an update moves out of
 * its VPC or into it.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsExpressClusterIntegrationTest {

    private static final String EXPRESS = "\"WithExpressConfiguration\": true";
    private static final String SIGNS_IN_WITH_IAM = "\"MasterUsername\": \"dbadmin\", "
            + "\"EnableIAMDatabaseAuthentication\": true, \"MasterUserAuthenticationType\": \"iam-db-auth\"";
    private static final String ON_GATEWAY =
            "\"EnableVPCNetworking\": false, \"EnableInternetAccessGateway\": true";
    private static final String IN_VPC = "\"EnableVPCNetworking\": true, \"EnableInternetAccessGateway\": false";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-express");

    @Test
    void anExpressClusterIsMadeWithItsWriterAndDeletedWithIt() {
        String id = output(stack.create(template(EXPRESS, false)), "ClusterId");

        DBCluster cluster = cluster(id);
        assertTrue(cluster.internetAccessGatewayEnabled());
        assertFalse(cluster.vpcNetworkingEnabled());
        assertEquals("postgres", cluster.masterUsername());
        assertTrue(cluster.storageEncrypted());
        String writer = cluster.dbClusterMembers().getFirst().dbInstanceIdentifier();
        assertEquals("db.serverless", instances(id).getFirst().dbInstanceClass());

        String retained = "\"BackupRetentionPeriod\": 7, \"DeletionProtection\": false";
        assertEquals(id, output(stack.update(template(EXPRESS + ", " + retained, false), "UPDATE_COMPLETE"),
                "ClusterId"));
        assertEquals(7, cluster(id).backupRetentionPeriod());
        assertEquals(writer, instances(id).getFirst().dbInstanceIdentifier());

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), instances(id));
        assertTrue(clusters().noneMatch(id::equals));
    }

    /** "Update requires: Replacement". */
    @Test
    void aClusterThatIsToHaveNoExpressConfigurationIsReplaced() {
        String id = output(stack.create(template(EXPRESS, false)), "ClusterId");
        String classic = "\"MasterUsername\": \"dbadmin\", \"MasterUserPassword\": \"password123\"";

        stack.update(template(classic, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(1, instances(id).size());
        assertEquals(1, clusters().count());

        String replaced = output(stack.update(template(classic, false), "UPDATE_COMPLETE"), "ClusterId");
        assertNotEquals(id, replaced);
        assertTrue(cluster(replaced).vpcNetworkingEnabled());
        assertEquals(List.of(replaced), clusters().toList());
        assertEquals(List.of(), instances(id));

        stack.update(template(EXPRESS, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(replaced), clusters().toList());
        assertEquals(List.of(), client().describeDBInstances().dbInstances().stream()
                .filter(instance -> instance.dbClusterIdentifier() != null
                        && instance.dbClusterIdentifier().startsWith(stack.name())).toList());
    }

    @Test
    void anInstanceThatDidNotComeWithTheClusterKeepsIt() {
        String id = output(stack.create(template(EXPRESS, false)), "ClusterId");
        String reader = id + "-r";
        client().createDBInstance(request -> request.dbInstanceIdentifier(reader).dbClusterIdentifier(id)
                .engine("aurora-postgresql").dbInstanceClass("db.r6g.large"));

        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.deleteStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "DELETE_FAILED");
        assertEquals(2, instances(id).size());

        client().deleteDBInstance(request -> request.dbInstanceIdentifier(reader).skipFinalSnapshot(true));
    }

    @Test
    void anUpdateMovesTheClusterAndAFailedOneMovesItBack() {
        String id = output(stack.create(template(SIGNS_IN_WITH_IAM + ", \"NetworkType\": \"IPV4\"", false)),
                "ClusterId");
        assertTrue(cluster(id).vpcNetworkingEnabled());
        List<String> groups = groups(id);
        assertFalse(groups.isEmpty());

        String onGateway = template(SIGNS_IN_WITH_IAM + ", " + ON_GATEWAY, false);
        stack.update(template(SIGNS_IN_WITH_IAM + ", " + ON_GATEWAY, true), "UPDATE_ROLLBACK_COMPLETE");
        assertInVpc(id, groups);
        assertEquals("IPV4", cluster(id).networkType());

        assertEquals(id, output(stack.update(onGateway, "UPDATE_COMPLETE"), "ClusterId"));
        assertOnGateway(id);

        String inVpc = SIGNS_IN_WITH_IAM + ", " + IN_VPC + ", \"NetworkType\": \"DUAL\"";
        stack.update(template(inVpc, true), "UPDATE_ROLLBACK_COMPLETE");
        assertOnGateway(id);
        stack.update(template(inVpc.replace("DUAL", "IPV4"), false), "UPDATE_COMPLETE");
        assertInVpc(id, groups);
    }

    /** The password of the master user is kept in no secret then, and no password signs in over the gateway. */
    @Test
    void aClusterWithAManagedPasswordGivesItUpOnItsWayOutOfTheVpc() {
        String managed = "\"MasterUsername\": \"dbadmin\", \"ManageMasterUserPassword\": true";
        String id = output(stack.create(template(managed, false)), "ClusterId");
        assertNotNull(cluster(id).masterUserSecret());

        stack.update(template(managed + ", " + ON_GATEWAY, false), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(cluster(id).vpcNetworkingEnabled());
        assertNotNull(cluster(id).masterUserSecret());

        stack.update(template(SIGNS_IN_WITH_IAM + ", " + ON_GATEWAY, true), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(cluster(id).vpcNetworkingEnabled());
        assertNotNull(cluster(id).masterUserSecret());

        stack.update(template(SIGNS_IN_WITH_IAM + ", " + ON_GATEWAY, false), "UPDATE_COMPLETE");
        assertOnGateway(id);
        assertNull(cluster(id).masterUserSecret());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"WithExpressConfiguration\": true, \"MasterUserPassword\": \"password123\" | MasterUserPassword",
            "\"WithExpressConfiguration\": true, \"KmsKeyId\": \"alias/aws/rds\" | KmsKeyId",
            "\"EnableInternetAccessGateway\": true, \"MasterUsername\": \"dbadmin\" | EnableVPCNetworking",
            "\"EnableVPCNetworking\": false, \"EnableInternetAccessGateway\": true, \"MasterUsername\": \"dbadmin\""
                    + " | EnableIAMDatabaseAuthentication"})
    void whatDoesNotGoTogetherCreatesNoCluster(String properties, String reason) {
        stack.create(template(properties, false), "ROLLBACK_COMPLETE");

        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains(reason),
                CfnStackWaits.failedResourceReason(stack.name()));
        assertEquals(0, clusters().count());
    }

    private void assertOnGateway(String id) {
        DBCluster cluster = cluster(id);
        assertTrue(cluster.internetAccessGatewayEnabled());
        assertFalse(cluster.vpcNetworkingEnabled());
        assertNull(cluster.dbSubnetGroup());
        assertNull(cluster.networkType());
        assertEquals(List.of(), groups(id));
    }

    private void assertInVpc(String id, List<String> groups) {
        DBCluster cluster = cluster(id);
        assertTrue(cluster.vpcNetworkingEnabled());
        assertFalse(cluster.internetAccessGatewayEnabled());
        assertEquals("default", cluster.dbSubnetGroup());
        assertEquals(groups, groups(id));
    }

    private List<String> groups(String id) {
        return cluster(id).vpcSecurityGroups().stream().map(group -> group.vpcSecurityGroupId()).toList();
    }

    private RdsClient client() {
        return stack.client(RdsClient.builder());
    }

    private DBCluster cluster(String id) {
        return client().describeDBClusters(request -> request.dbClusterIdentifier(id)).dbClusters().getFirst();
    }

    /** The clusters of this stack. */
    private Stream<String> clusters() {
        return client().describeDBClusters().dbClusters().stream().map(DBCluster::dbClusterIdentifier)
                .filter(id -> id.startsWith(stack.name()));
    }

    private List<DBInstance> instances(String clusterId) {
        return client().describeDBInstances().dbInstances().stream()
                .filter(instance -> clusterId.equals(instance.dbClusterIdentifier())).toList();
    }

    /** The cluster with {@code properties}, and where {@code fails} a resource after it that can't be made. */
    private static String template(String properties, boolean fails) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DeletionPolicy": "Delete",
                    "UpdateReplacePolicy": "Delete", "Properties": {"Engine": "aurora-postgresql", %s}}%s},
                 "Outputs": {"ClusterId": {"Value": {"Ref": "Cluster"}}}}
                """.formatted(properties, fails ? CfnStackWaits.failingResourceAfter("Cluster") : "");
    }
}
