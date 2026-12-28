package io.floci.aws.services.rds;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * A ModifyDBCluster setting {@code EnableVPCNetworking} needs rds:EnableVpcNetworking on the cluster beside
 * rds:ModifyDBCluster, as the Service Reference lists the action for the operation and botocore names the flag after
 * it; one setting it to false needs rds:DisableVpcNetworking, and one leaving it unset only its own action. The checks
 * run before the cluster lookup, so a caller they allow gets {@code DBClusterNotFoundFault} for a cluster that does not
 * exist, and the tests need no Docker.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RdsClusterFlagIamEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String CLUSTER_PREFIX = "arn:aws:rds:us-east-1:000000000000:cluster:";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** The handler reads the flag letter case aside, so {@code TRUE} needs the action as {@code true} does. */
    @ParameterizedTest
    @CsvSource({"EnableVPCNetworking, true, rds:DisableVpcNetworking",
            "EnableVPCNetworking, TRUE, rds:DisableVpcNetworking",
            "EnableVPCNetworking, false, rds:EnableVpcNetworking",
            "EnableVPCNetworking, False, rds:EnableVpcNetworking",
            "EnableInternetAccessGateway, true, rds:DisableInternetAccessGateway",
            "EnableInternetAccessGateway, false, rds:EnableInternetAccessGateway"})
    void settingTheFlagWithoutItsActionIsDenied(String flag, String value, String other) {
        String cluster = uniqueName("flag-denied");
        String user = uniqueName("flag-denied");
        String accessKeyId = createUser(user);
        userPolicy(user, statement("Allow", "rds:ModifyDBCluster", "*") + "," + statement("Allow", other, "*"));

        modify(accessKeyId, cluster).formParam(flag, value).when().post("/").then()
                .statusCode(403).body(containsString("AccessDenied"));
    }

    @ParameterizedTest
    @CsvSource({"EnableVPCNetworking, true, rds:EnableVpcNetworking",
            "EnableVPCNetworking, false, rds:DisableVpcNetworking",
            "EnableInternetAccessGateway, true, rds:EnableInternetAccessGateway",
            "EnableInternetAccessGateway, false, rds:DisableInternetAccessGateway"})
    void settingTheFlagWithItsActionOnTheClusterPassesTheIamCheck(String flag, String value, String needed) {
        String cluster = uniqueName("flag-allowed");
        String user = uniqueName("flag-allowed");
        String accessKeyId = createUser(user);
        userPolicy(user, statement("Allow", "rds:ModifyDBCluster", "*") + ","
                + statement("Allow", needed, CLUSTER_PREFIX + cluster));

        assertClusterNotFound(modify(accessKeyId, cluster).formParam(flag, value));
    }

    @Test
    void leavingTheFlagUnsetNeedsOnlyTheOperationsAction() {
        String cluster = uniqueName("flag-unset");
        String user = uniqueName("flag-unset");
        String accessKeyId = createUser(user);
        userPolicy(user, statement("Allow", "rds:ModifyDBCluster", "*"));

        assertClusterNotFound(modify(accessKeyId, cluster));
    }

    private static RequestSpecification modify(String accessKeyId, String cluster) {
        return given()
                .header("Authorization", auth(accessKeyId, "rds"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ModifyDBCluster")
                .formParam("Version", "2014-10-31")
                .formParam("DBClusterIdentifier", cluster);
    }

    private static void assertClusterNotFound(RequestSpecification request) {
        request.when().post("/").then().statusCode(404).body(containsString("DBClusterNotFoundFault"));
    }

    private String createUser(String user) {
        return EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), user).accessKeyId();
    }

    private void userPolicy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p", policyOf(statements));
    }
}
