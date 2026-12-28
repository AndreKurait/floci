package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** The logging of a vector bucket follows the template, for whoever may read the settings of the bucket it goes to. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationS3VectorsLoggingIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ENABLED = "vectorBucketLoggingStatus.loggingEnabled";
    private static final String TAGGED = ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"search\"}]";

    private final String target = "target-" + suffix;

    @BeforeEach
    void createTheTarget() {
        EnforcementFixtures.createVersionedBucket(cleanup, port(), auth(account, "s3"), target);
    }

    @Test
    void loggingFollowsTheTemplate() {
        deploy("CreateStack", root, template(logging("first/"), ""), "CREATE_COMPLETE");
        logged().statusCode(200).body(ENABLED + ".targetBucket", equalTo(target))
                .body(ENABLED + ".targetPrefix", equalTo("first/"));

        deploy("UpdateStack", root, template(logging("second/"), CfnStackWaits.failingResourceAfter("Vectors")),
                "UPDATE_ROLLBACK_COMPLETE");
        logged().statusCode(200).body(ENABLED + ".targetPrefix", equalTo("first/"));

        deploy("UpdateStack", root, template(logging("third/"), ""), "UPDATE_COMPLETE");
        logged().statusCode(200).body(ENABLED + ".targetPrefix", equalTo("third/"));

        deploy("UpdateStack", root, template("", ""), "UPDATE_COMPLETE");
        logged().statusCode(200).body(ENABLED, equalTo(null));
    }

    @Test
    void aCallerThatMayNotReadTheTargetsSettingsGetsNoVectorBucket() {
        String reads = "s3:GetBucketObjectLockConfiguration";
        String delete = "s3vectors:DeleteVectorBucket";
        String rest = allow("s3vectors:CreateVectorBucket", "s3vectors:PutVectorBucketLogging", "s3:ListBucket",
                "s3:GetBucketLocation", "s3:GetEncryptionConfiguration");

        assertCreateRefused(caller(STACKS_ONLY, rest, allow(delete)), template(logging("first/"), ""), reads, target);

        logged().statusCode(404);
        deleteStack(root);
        assertCreateRefusedAndKept(caller(STACKS_ONLY, rest), template(logging("first/"), ""), reads, delete);
        logged().statusCode(200).body(ENABLED, equalTo(null));
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, rest, allow(reads)), template(logging("first/"), ""),
                "CREATE_COMPLETE");
    }

    // Catches: an update of the tags alone asking its caller for s3:ListBucket and three more actions on the target,
    // which only a change of the logging needs.
    @Test
    void anUpdateLeavingTheLoggingAloneAsksItsCallerNothingOfTheTarget() {
        deploy("CreateStack", root, template(logging("first/"), ""), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("s3vectors:TagResource")),
                template(logging("first/") + TAGGED, ""), "UPDATE_COMPLETE");

        logged().statusCode(200).body(ENABLED + ".targetPrefix", equalTo("first/"));
    }

    // Catches: an update of the tags alone putting the template's logging back, for a caller without the right to.
    @Test
    void anUpdateOfTheTagsLeavesTheLoggingChangedOutsideTheStack() {
        deploy("CreateStack", root, template(logging("first/"), ""), "CREATE_COMPLETE");
        given().port(port()).header("Authorization", auth(account, "s3vectors")).contentType("application/json")
                .body(Map.of("vectorBucketName", "vectors-" + suffix, "vectorBucketLoggingStatus",
                        Map.of("loggingEnabled", Map.of("targetBucket", target, "targetPrefix", "by-hand/",
                                "targetObjectKeyFormat", Map.of("partitionedPrefix",
                                        Map.of("partitionDateSource", "DeliveryTime"))))))
                .when().post("/PutVectorBucketLogging").then().statusCode(200);

        deploy("UpdateStack", caller(STACKS_ONLY, allow("s3vectors:TagResource")),
                template(logging("first/") + TAGGED, ""), "UPDATE_COMPLETE");

        logged().statusCode(200).body(ENABLED + ".targetPrefix", equalTo("by-hand/"));
    }

    @Test
    void anUpdateChangingTheLoggingAsksItsCallerForTheTargetsSettings() {
        deploy("CreateStack", root, template(logging("first/"), ""), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("s3vectors:PutVectorBucketLogging")),
                template(logging("second/"), ""), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: s3:ListBucket"));
        logged().statusCode(200).body(ENABLED + ".targetPrefix", equalTo("first/"));
    }

    private ValidatableResponse logged() {
        return given().port(port()).header("Authorization", auth(account, "s3vectors"))
                .contentType("application/json").body(Map.of("vectorBucketName", "vectors-" + suffix))
                .when().post("/GetVectorBucketLogging").then();
    }

    private String logging(String prefix) {
        return """
                , "LoggingConfiguration": {"TargetBucket": "%s", "TargetPrefix": "%s", "TargetObjectKeyFormat":
                  {"PartitionedPrefix": {"PartitionDateSource": "DeliveryTime"}}}""".formatted(target, prefix);
    }

    private String template(String logging, String more) {
        return """
                {"Resources": {"Vectors": {"Type": "AWS::S3Vectors::VectorBucket", "Properties": {
                  "VectorBucketName": "vectors-%s"%s}}%s}}""".formatted(suffix, logging, more);
    }
}
