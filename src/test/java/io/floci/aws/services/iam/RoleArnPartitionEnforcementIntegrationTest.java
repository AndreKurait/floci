package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * With {@code iam.enforcement-enabled=true}, a role ARN names its role only in the partition the role was created in,
 * so STS {@code AssumeRole} decides and issues credentials for the role it names by its own ARN: one naming it in
 * another partition names no role.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RoleArnPartitionEnforcementIntegrationTest {

    private static final String ACCOUNT = "111111111111";

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    // Catches: a role ARN of another partition decided apart from the stored role's ARN, which the role's own ARN
    // decides.
    @Test
    void aDenyOnTheRolesArnHoldsWhicheverPartitionTheRequestNamesItIn() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String roleArn = createRole("partition-denied-" + suffix);
        UserCredentials caller = caller("partition-denied-caller-" + suffix, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*"},
                  {"Effect":"Deny","Action":"sts:AssumeRole","Resource":"%s"}]}""".formatted(roleArn));

        assumeRole(caller, roleArn, "us-east-1").then().statusCode(403);
        // Signed for a Region of the ARN's partition, the request is decided on the ARN it names.
        assumeRole(caller, inAnotherPartition(roleArn), "cn-north-1").then().statusCode(403)
                .body(containsString("AccessDenied"))
                .body(not(containsString("<Credentials>")));
    }

    @Test
    void aRoleIsAssumedByItsOwnArnOnly() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String roleArn = createRole("partition-own-" + suffix);
        UserCredentials caller = caller("partition-own-caller-" + suffix, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*"}]}""");

        assumeRole(caller, roleArn, "us-east-1").then().statusCode(200).body(containsString("<Credentials>"));
        assumeRole(caller, inAnotherPartition(roleArn), "us-east-1").then().statusCode(403)
                .body(not(containsString("<Credentials>")));
        assumeRole(caller, inAnotherPartition(roleArn), "cn-north-1").then().statusCode(403)
                .body(not(containsString("<Credentials>")));
    }

    private static String inAnotherPartition(String roleArn) {
        return "arn:aws-cn:" + roleArn.substring("arn:aws:".length());
    }

    private String createRole(String role) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", role, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"iam:ListUsers","Resource":"*"}]}""");
    }

    private UserCredentials caller(String user, String policy) {
        String iamAuth = auth(ACCOUNT, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), iamAuth, user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), iamAuth, user, "assume", policy);
        return caller;
    }

    private Response assumeRole(UserCredentials caller, String roleArn, String region) {
        return given().port(baseUri.getPort())
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(caller.accessKeyId(), region, "sts"))
                .formParam("Action", "AssumeRole")
                .formParam("RoleArn", roleArn)
                .formParam("RoleSessionName", EnforcementFixtures.SESSION_NAME)
                .when().post("/");
    }
}
