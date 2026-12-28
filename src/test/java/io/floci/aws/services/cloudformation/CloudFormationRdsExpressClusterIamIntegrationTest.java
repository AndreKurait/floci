package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.RdsMockEnforcementProfile;
import io.floci.aws.testing.RdsRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a stack's caller needs to say how clients reach a DB cluster, beside the right to create or change the cluster:
 * the same as for the requests made directly, and for an express configuration that for the DB instance that comes and
 * goes with it.
 */
@QuarkusTest
@TestProfile(RdsMockEnforcementProfile.class)
class CloudFormationRdsExpressClusterIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String EXPRESS = cluster("\"WithExpressConfiguration\":true");
    private static final String SIGNS_IN_WITH_IAM = "\"MasterUsername\":\"dbadmin\","
            + "\"EnableIAMDatabaseAuthentication\":true,\"MasterUserAuthenticationType\":\"iam-db-auth\"";
    private static final String ON_GATEWAY = cluster(SIGNS_IN_WITH_IAM
            + ",\"EnableVPCNetworking\":false,\"EnableInternetAccessGateway\":true");
    private static final String CREATE = "rds:CreateDBCluster";
    private static final String CREATE_WRITER = "rds:CreateDBInstance";
    private static final String MODIFY = "rds:ModifyDBCluster";
    private static final String ENABLE_GATEWAY = "rds:EnableInternetAccessGateway";
    private static final String DISABLE_GATEWAY = "rds:DisableInternetAccessGateway";
    private static final String ENABLE_VPC = "rds:EnableVpcNetworking";
    private static final String DISABLE_VPC = "rds:DisableVpcNetworking";

    private RdsClient rds;

    @BeforeEach
    void openClient() {
        rds = RdsRequests.rdsClient("us-east-1", account);
    }

    @AfterEach
    void closeClient() {
        rds.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {CREATE, CREATE_WRITER, ENABLE_GATEWAY})
    void anExpressConfigurationNeedsWhatItSetsUp(String missing) {
        assertCreateRefused(caller(STACKS_ONLY, allow(List.of(CREATE, CREATE_WRITER, ENABLE_GATEWAY).stream()
                .filter(action -> !action.equals(missing)).toArray(String[]::new))), EXPRESS, missing, "");
        assertEquals(List.of(), rds.describeDBClusters().dbClusters());
    }

    @Test
    void anExpressConfigurationNeedsNothingElse() {
        deploy("CreateStack", caller(STACKS_ONLY, allow(CREATE, CREATE_WRITER, ENABLE_GATEWAY)), EXPRESS,
                "CREATE_COMPLETE");
        assertTrue(described().internetAccessGatewayEnabled());
    }

    /** It starts on the gateway, by the Aurora user guide, so it needs that right too. */
    @ParameterizedTest
    @ValueSource(strings = {ENABLE_GATEWAY, ENABLE_VPC})
    void anExpressConfigurationInAVpcNeedsBothWays(String missing) {
        String template = cluster("\"WithExpressConfiguration\":true,\"EnableVPCNetworking\":true,"
                + "\"EnableInternetAccessGateway\":false");
        assertCreateRefused(caller(STACKS_ONLY, allow(List.of(CREATE, CREATE_WRITER, ENABLE_GATEWAY, ENABLE_VPC,
                DISABLE_GATEWAY).stream().filter(action -> !action.equals(missing)).toArray(String[]::new))),
                template, missing, "");
        assertEquals(List.of(), rds.describeDBClusters().dbClusters());
    }

    @ParameterizedTest
    @ValueSource(strings = {DISABLE_VPC, ENABLE_GATEWAY})
    void aClusterWithoutAVpcNeedsWhatItsFlagsSay(String missing) {
        assertCreateRefused(caller(STACKS_ONLY, allow(List.of(CREATE, DISABLE_VPC, ENABLE_GATEWAY).stream()
                .filter(action -> !action.equals(missing)).toArray(String[]::new))), ON_GATEWAY, missing, "");
        assertEquals(List.of(), rds.describeDBClusters().dbClusters());
    }

    @ParameterizedTest
    @ValueSource(strings = {MODIFY, DISABLE_VPC, ENABLE_GATEWAY})
    void aMoveNeedsWhatItTurnsOnAndOff(String missing) {
        deploy("CreateStack", root, cluster(SIGNS_IN_WITH_IAM), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow(List.of(MODIFY, DISABLE_VPC, ENABLE_GATEWAY).stream()
                .filter(action -> !action.equals(missing)).toArray(String[]::new))), ON_GATEWAY,
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString("is not authorized to perform: " + missing));
        assertTrue(described().vpcNetworkingEnabled());
    }

    @Test
    void aMoveIsTakenBackByOneWhoMayMoveItBack() {
        deploy("CreateStack", root, cluster(SIGNS_IN_WITH_IAM), "CREATE_COMPLETE");

        assertUndoRefused(caller(STACKS_ONLY, allow(MODIFY, DISABLE_VPC, ENABLE_GATEWAY, DISABLE_GATEWAY)), ON_GATEWAY,
                ENABLE_VPC);
        assertTrue(described().internetAccessGatewayEnabled());

        continueRollback(caller(STACKS_ONLY, allow(MODIFY, ENABLE_VPC, DISABLE_GATEWAY)), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(described().vpcNetworkingEnabled());
    }

    @Test
    void theWriterGoesWithTheClusterForOneWhoMayDeleteIt() {
        deploy("CreateStack", root, EXPRESS, "CREATE_COMPLETE");
        Map<String, String> deleter = caller(STACKS_ONLY, allow("rds:DeleteDBCluster"));

        cfn("DeleteStack", deleter).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: rds:DeleteDBInstance"));
        assertEquals(1, described().dbClusterMembers().size());

        deleteStack(caller(STACKS_ONLY, allow("rds:DeleteDBCluster", "rds:DeleteDBInstance")));
        assertEquals(List.of(), rds.describeDBClusters().dbClusters());
        assertEquals(List.of(), rds.describeDBInstances().dbInstances());
    }

    @Test
    void aReplacementAsksForTheWriterItDisplacesBeforeItMakesAnything() {
        deploy("CreateStack", root, EXPRESS, "CREATE_COMPLETE");
        String writer = described().dbClusterMembers().getFirst().dbInstanceIdentifier();
        String classic = cluster("\"MasterUsername\":\"dbadmin\",\"MasterUserPassword\":\"password123\"");

        deploy("UpdateStack", caller(STACKS_ONLY, allow(CREATE, "rds:DeleteDBCluster")), classic,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: rds:DeleteDBInstance"));
        assertEquals(writer, described().dbClusterMembers().getFirst().dbInstanceIdentifier());

        deploy("UpdateStack", caller(STACKS_ONLY, allow(CREATE, "rds:DeleteDBCluster", "rds:DeleteDBInstance")),
                classic, "UPDATE_COMPLETE");
        assertEquals(List.of(), rds.describeDBInstances().dbInstances());
    }

    private DBCluster described() {
        List<DBCluster> clusters = rds.describeDBClusters().dbClusters();
        assertEquals(1, clusters.size());
        return clusters.getFirst();
    }

    private static String cluster(String properties) {
        return "{\"Resources\":{\"Resource\":{\"Type\":\"AWS::RDS::DBCluster\",\"DeletionPolicy\":\"Delete\","
                + "\"UpdateReplacePolicy\":\"Delete\",\"Properties\":{\"Engine\":\"aurora-postgresql\"," + properties
                + "}}}}";
    }
}
