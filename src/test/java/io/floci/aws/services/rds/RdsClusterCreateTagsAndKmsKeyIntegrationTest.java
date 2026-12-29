package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testing.RdsRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.Arrays;

import static io.floci.aws.testing.RdsRequests.createAuroraPostgresCluster;
import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Tags and KmsKeyId of a CreateDBCluster request are kept, so ListTagsForResource and DescribeDBClusters return
 * them. Without that a caller that reads them back, such as the Terraform AWS provider, sees an empty
 * {@code tags_all} and a missing {@code kms_key_id} right after the create, and plans to replace the cluster.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsClusterCreateTagsAndKmsKeyIntegrationTest {

    private static final String ID = "create-options-cluster";

    private String key;

    @BeforeEach
    void createKey() {
        key = key();
    }

    @AfterEach
    void cleanUp() {
        rds("DeleteDBCluster").formParam("DBClusterIdentifier", ID)
                .formParam("SkipFinalSnapshot", "true").when().post("/");
    }

    @Test
    void tagsGivenAtCreateAreReadableThroughListTagsForResource() {
        String arn = createAuroraPostgresCluster(ID)
                .formParam("Tags.Tag.1.Key", "Accounting").formParam("Tags.Tag.1.Value", "gna")
                .formParam("Tags.Tag.2.Key", "BusinessSolution").formParam("Tags.Tag.2.Value", "gue")
                .when().post("/").then().statusCode(200)
                .extract().path("CreateDBClusterResponse.CreateDBClusterResult.DBCluster.DBClusterArn");

        rds("ListTagsForResource").formParam("ResourceName", arn)
                .when().post("/").then().statusCode(200)
                .body(containsString("<Key>Accounting</Key>"))
                .body(containsString("<Value>gna</Value>"))
                .body(containsString("<Key>BusinessSolution</Key>"))
                .body(containsString("<Value>gue</Value>"));
    }

    @Test
    void tagsAreAlsoReturnedAsTheTagListOfDescribeDbClusters() {
        // The Terraform AWS provider reads a cluster's tags from here, not from ListTagsForResource.
        createAuroraPostgresCluster(ID)
                .formParam("Tags.Tag.1.Key", "Accounting").formParam("Tags.Tag.1.Value", "gna")
                .when().post("/").then().statusCode(200)
                .body(containsString("<TagList><Tag><Key>Accounting</Key><Value>gna</Value></Tag></TagList>"));

        rds("DescribeDBClusters").formParam("DBClusterIdentifier", ID)
                .when().post("/").then().statusCode(200)
                .body(containsString("<TagList><Tag><Key>Accounting</Key><Value>gna</Value></Tag></TagList>"));
    }

    @Test
    void tagsAreAlsoReadInTheMemberForm() {
        String arn = createAuroraPostgresCluster(ID)
                .formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", "platform")
                .when().post("/").then().statusCode(200)
                .extract().path("CreateDBClusterResponse.CreateDBClusterResult.DBCluster.DBClusterArn");

        rds("ListTagsForResource").formParam("ResourceName", arn)
                .when().post("/").then().statusCode(200)
                .body(containsString("<Key>team</Key>"))
                .body(containsString("<Value>platform</Value>"));
    }

    @Test
    void kmsKeyIdRoundTripsFromCreateToDescribe() {
        createAuroraPostgresCluster(ID)
                .formParam("StorageEncrypted", "true").formParam("KmsKeyId", key)
                .when().post("/").then().statusCode(200)
                .body(containsString("<KmsKeyId>" + key + "</KmsKeyId>"));

        rds("DescribeDBClusters").formParam("DBClusterIdentifier", ID)
                .when().post("/").then().statusCode(200)
                .body(containsString("<StorageEncrypted>true</StorageEncrypted>"))
                .body(containsString("<KmsKeyId>" + key + "</KmsKeyId>"));
    }

    /** A snapshot has the key of its cluster, and a restored cluster that of its source unless it gets one. */
    @Test
    void aRestoredClusterHasTheKeyOfItsSourceOrItsOwn() {
        String other = key();
        try (RdsClient rds = RdsRequests.rdsClient("us-east-1", "000000000000")) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(ID).engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123").storageEncrypted(true)
                    .kmsKeyId(key));
            assertEquals(key, rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier(ID)
                    .dbClusterSnapshotIdentifier(ID + "-snapshot")).dbClusterSnapshot().kmsKeyId());
            for (String named : Arrays.asList(null, other)) {
                String expected = named == null ? key : named;
                DBCluster restored = rds.restoreDBClusterFromSnapshot(request -> request
                        .dbClusterIdentifier(ID + "-restored").snapshotIdentifier(ID + "-snapshot")
                        .engine("aurora-postgresql").kmsKeyId(named)).dbCluster();
                assertEquals(expected, restored.kmsKeyId());
                assertTrue(restored.storageEncrypted());
                delete(rds, ID + "-restored");
                assertEquals(expected, rds.restoreDBClusterToPointInTime(request -> request
                        .dbClusterIdentifier(ID + "-restored").sourceDBClusterIdentifier(ID)
                        .useLatestRestorableTime(true).kmsKeyId(named)).dbCluster().kmsKeyId());
                delete(rds, ID + "-restored");
            }
            rds.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(ID + "-snapshot"));
        }
    }

    /** An encrypted cluster can be made from an unencrypted snapshot, and not from an unencrypted cluster. */
    @Test
    void aKeyEncryptsWhatIsRestoredFromAnUnencryptedSnapshotOnly() {
        try (RdsClient rds = RdsRequests.rdsClient("us-east-1", "000000000000")) {
            rds.createDBCluster(request -> request.dbClusterIdentifier(ID).engine("aurora-postgresql")
                    .masterUsername("dbadmin").masterUserPassword("password123"));
            rds.createDBClusterSnapshot(request -> request.dbClusterIdentifier(ID)
                    .dbClusterSnapshotIdentifier(ID + "-snapshot"));

            RdsException refused = assertThrows(RdsException.class, () -> rds.restoreDBClusterToPointInTime(
                    request -> request.dbClusterIdentifier(ID + "-restored").sourceDBClusterIdentifier(ID)
                            .useLatestRestorableTime(true).kmsKeyId(key)));
            assertEquals("InvalidParameterCombination", refused.awsErrorDetails().errorCode());
            DBCluster restored = rds.restoreDBClusterFromSnapshot(request -> request
                    .dbClusterIdentifier(ID + "-restored").snapshotIdentifier(ID + "-snapshot")
                    .engine("aurora-postgresql").kmsKeyId(key)).dbCluster();

            assertTrue(restored.storageEncrypted());
            assertEquals(key, restored.kmsKeyId());
            delete(rds, ID + "-restored");
            rds.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(ID + "-snapshot"));
        }
    }

    private static String key() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "000000000000", Region.US_EAST_1)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private static void delete(RdsClient rds, String cluster) {
        rds.deleteDBCluster(request -> request.dbClusterIdentifier(cluster).skipFinalSnapshot(true));
    }

    @Test
    void aClusterCreatedWithoutThemHasNoTagsAndNoKmsKeyId() {
        String arn = createAuroraPostgresCluster(ID).when().post("/").then().statusCode(200)
                .body(not(containsString("<KmsKeyId>")))
                .extract().path("CreateDBClusterResponse.CreateDBClusterResult.DBCluster.DBClusterArn");

        rds("ListTagsForResource").formParam("ResourceName", arn)
                .when().post("/").then().statusCode(200)
                .body(not(containsString("<Key>")));
        rds("DescribeDBClusters").formParam("DBClusterIdentifier", ID)
                .when().post("/").then().statusCode(200)
                .body(not(containsString("<KmsKeyId>")));
    }
}
