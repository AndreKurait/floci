package io.floci.aws.services.cloudhsmv2;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * CloudHSM's operations are checked on the cluster or backup whose id they give, which ends its ARN though the
 * Service Authorization Reference calls it a name.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudHsmV2ResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-central-1";
    private static final String ARNS = "arn:aws:cloudhsm:" + REGION + ":" + ACCOUNT + ":";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String user = "hsm-" + UUID.randomUUID().toString().substring(0, 8);
    private String caller;
    private String ownCluster;
    private String otherCluster;
    private String ownBackup;
    private String otherBackup;

    @BeforeAll
    static void readAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createAUserAndTwoClusters() {
        caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user).accessKeyId();
        ownCluster = cluster(ACCOUNT, "");
        otherCluster = cluster(ACCOUNT, "");
        ownBackup = backup(ownCluster);
        otherBackup = backup(otherCluster);
        policy(statement("Allow", "cloudhsm:*", ARNS + "cluster/" + ownCluster) + ","
                + statement("Allow", "cloudhsm:*", ARNS + "backup/" + ownBackup));
    }

    @Test
    void aClusterAndABackupAreCheckedByTheirIds() {
        refused("ModifyCluster", "cluster/" + otherCluster, clusterId(otherCluster, "\"HsmType\":\"hsm2m.medium\""));
        refused("DeleteCluster", "cluster/" + otherCluster, clusterId(otherCluster, null));
        refused("ModifyBackupAttributes", "backup/" + otherBackup, backupId(otherBackup, "\"NeverExpires\":true"));
        refused("DeleteBackup", "backup/" + otherBackup, backupId(otherBackup, null));

        call(caller, "ModifyCluster", clusterId(ownCluster, "\"HsmType\":\"hsm2m.medium\"")).statusCode(200);
        call(caller, "ModifyBackupAttributes", backupId(ownBackup, "\"NeverExpires\":true")).statusCode(200);
        call(caller, "DeleteBackup", backupId(ownBackup, null)).statusCode(200);
        call(caller, "DeleteCluster", clusterId(ownCluster, null)).statusCode(200);
    }

    @Test
    void aRestoreIsCheckedOnTheBackupItNamesByIdOrArn() {
        refused("CreateCluster", "backup/" + otherBackup, restoring(otherBackup));
        refused("CreateCluster", "backup/" + otherBackup, restoring(ARNS + "backup/" + otherBackup));
        cluster(caller, sourceBackup(ownBackup));
        cluster(caller, sourceBackup(ARNS + "backup/" + ownBackup));

        // What is neither an id nor an ARN of the Region names no backup, so none is used that IAM was not asked about.
        for (String unread : List.of("a/backup/" + otherBackup,
                "arn:aws:cloudhsm:us-east-1:" + ACCOUNT + ":backup/" + otherBackup)) {
            call(ACCOUNT, "CreateCluster", restoring(unread)).statusCode(400)
                    .body("__type", equalTo("CloudHsmInvalidRequestException"));
        }
        call(ACCOUNT, "GetResourcePolicy", "{\"ResourceArn\":\"" + otherBackup + "\"}").statusCode(400)
                .body("__type", equalTo("CloudHsmInvalidRequestException"));
    }

    @Test
    void aTagCallIsCheckedOnWhatItsIdNamesAndItsTagsAnswerACondition() {
        String tags = "\"TagList\":[{\"Key\":\"team\",\"Value\":\"blue\"}]";
        refused("TagResource", "cluster/" + otherCluster, resourceId(otherCluster, tags));
        refused("TagResource", "backup/" + otherBackup, resourceId(otherBackup, tags));
        refused("ListTags", "backup/" + otherBackup, resourceId(otherBackup, null));
        call(caller, "TagResource", resourceId(ownCluster, tags)).statusCode(200);
        call(caller, "TagResource", resourceId(ownBackup, tags)).statusCode(200);

        policy("""
                {"Effect":"Allow","Action":"cloudhsm:*","Resource":"*","Condition":\
                {"StringEquals":{"aws:ResourceTag/team":"blue"}}}""");
        refused("DeleteBackup", "backup/" + otherBackup, backupId(otherBackup, null));
        refused("DeleteCluster", "cluster/" + otherCluster, clusterId(otherCluster, null));
        call(caller, "DeleteBackup", backupId(ownBackup, null)).statusCode(200);
        call(caller, "DeleteCluster", clusterId(ownCluster, null)).statusCode(200);
    }

    private String cluster(String principal, String more) {
        String id = call(principal, "CreateCluster", creating(more)).statusCode(200).extract()
                .path("Cluster.ClusterId");
        cleanup.register(() -> call(ACCOUNT, "DeleteCluster", clusterId(id, null)));
        return id;
    }

    private String backup(String cluster) {
        return call(ACCOUNT, "DescribeBackups", "{\"Filters\":{\"clusterIds\":[\"" + cluster + "\"]}}")
                .statusCode(200).extract().path("Backups[0].BackupId");
    }

    private static String creating(String more) {
        return "{\"HsmType\":\"hsm1.medium\",\"SubnetIds\":[\"subnet-abcdef01\"]" + more + "}";
    }

    private static String restoring(String backup) {
        return creating(sourceBackup(backup));
    }

    private static String sourceBackup(String backup) {
        return ",\"SourceBackupId\":\"" + backup + "\"";
    }

    private static String clusterId(String id, String more) {
        return naming("ClusterId", id, more);
    }

    private static String backupId(String id, String more) {
        return naming("BackupId", id, more);
    }

    private static String resourceId(String id, String more) {
        return naming("ResourceId", id, more);
    }

    private static String naming(String member, String id, String more) {
        return "{\"" + member + "\":\"" + id + "\"" + (more == null ? "" : "," + more) + "}";
    }

    private void refused(String operation, String resource, String body) {
        call(caller, operation, body).statusCode(400).body("__type", containsString("AccessDeniedException"))
                .body("message", containsString("on resource: " + ARNS + resource));
    }

    private ValidatableResponse call(String principal, String operation, String body) {
        return given().port(endpoint.getPort())
                .header("X-Amz-Target", "BaldrApiService." + operation)
                .header("Authorization", EnforcementFixtures.auth(principal, REGION, "cloudhsm"))
                .contentType("application/x-amz-json-1.1")
                .body(body).post("/").then();
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam(), user, "hsm", policyOf(statements));
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }
}
