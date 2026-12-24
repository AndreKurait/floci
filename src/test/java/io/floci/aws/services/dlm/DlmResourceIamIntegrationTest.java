package io.floci.aws.services.dlm;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** Data Lifecycle Manager's routes are checked on the lifecycle policy whose id their path gives. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DlmResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ARNS = "arn:aws:dlm:us-east-1:" + ACCOUNT + ":policy/";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aLifecyclePolicyIsCheckedByTheIdInThePath() {
        String own = policy();
        String other = policy();
        String user = "dlm-" + UUID.randomUUID().toString().substring(0, 8);
        String iam = EnforcementFixtures.auth(ACCOUNT, "iam");
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "dlm",
                policyOf(statement("Allow", "dlm:*", ARNS + own)));

        dlm(caller).get("/policies/" + own).then().statusCode(200);
        dlm(caller).body("{\"Description\":\"weekly\"}").patch("/policies/" + own).then().statusCode(200);
        dlm(caller).get("/policies/" + other).then().statusCode(403).body(containsString(ARNS + other));
        dlm(caller).body("{\"Description\":\"weekly\"}").patch("/policies/" + other).then().statusCode(403);
        dlm(caller).delete("/policies/" + other).then().statusCode(403);
        dlm(caller).delete("/policies/" + own).then().statusCode(200);
    }

    private String policy() {
        String id = dlm(ACCOUNT).body("""
                        {"Description":"daily","State":"ENABLED","ExecutionRoleArn":"arn:aws:iam::%s:role/dlm",
                         "PolicyDetails":{"PolicyType":"EBS_SNAPSHOT_MANAGEMENT","ResourceTypes":["VOLUME"],
                         "TargetTags":[{"Key":"backup","Value":"true"}],"Schedules":[{"Name":"daily",
                         "CreateRule":{"Interval":24,"IntervalUnit":"HOURS"},"RetainRule":{"Count":1}}]}}
                        """.formatted(ACCOUNT))
                .post("/policies").then().statusCode(200).extract().path("PolicyId");
        cleanup.register(() -> dlm(ACCOUNT).delete("/policies/" + id));
        return id;
    }

    private RequestSpecification dlm(String principal) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(principal, "dlm"));
    }
}
