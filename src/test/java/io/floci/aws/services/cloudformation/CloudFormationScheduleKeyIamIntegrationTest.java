package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Scheduler encrypts the payload of a stack's schedule with its customer managed key as who the stack acts as: its
 * service role, or the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationScheduleKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String SCHEDULES = allow("scheduler:*", "iam:PassRole");

    // Catches: a stack that puts a schedule under a key neither its role nor its caller has a permission on.
    @Test
    void aStacksScheduleUnderAKeyNeedsTheRightToUseTheKey() {
        String key = key("first");
        String other = key("other");
        String role = EnforcementFixtures.createRole(cleanup, port(), account, "/", "target-" + suffix,
                serviceTrust("scheduler.amazonaws.com"), NOTHING);
        String template = resource("AWS::Scheduler::Schedule", """
                "Name": "%s", "ScheduleExpression": "rate(1 hour)", "State": "DISABLED", "KmsKeyArn": "%s",
                "FlexibleTimeWindow": {"Mode": "OFF"},
                "Target": {"Arn": "arn:aws:sqs:us-east-1:%s:nowhere", "RoleArn": "%s", "Input": "{}"}"""
                .formatted(stack, key, account, role));
        Map<String, String> without = caller(STACKS_ONLY, SCHEDULES);
        String unable = "Unable to access the KMS key ";

        createAs(without, template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(unable + key));
        deleteStack(without);

        Map<String, String> with = caller(STACKS_ONLY, SCHEDULES, statement("Allow", "kms:DescribeKey", key),
                statement("Allow", "kms:GenerateDataKey", key));
        deploy("CreateStack", with, template, "CREATE_COMPLETE");
        assertEquals(key, stored().getString("KmsKeyArn"));

        deploy("UpdateStack", with, template.replace(key, other).replace("1 hour", "2 hours"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString(unable + other));
        assertEquals(key, stored().getString("KmsKeyArn"));
        assertEquals("rate(1 hour)", stored().getString("ScheduleExpression"));

        // The rollback puts back a schedule under a key its caller has no permission on, as it was there before.
        send("UpdateStack", caller(STACKS_ONLY, SCHEDULES),
                failingAfter("Resource", template.replace("\"KmsKeyArn\": \"" + key + "\",", "")), null);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", terminal());
        assertEquals(key, stored().getString("KmsKeyArn"));

        String executionRole = serviceRole("stack", SCHEDULES + "," + statement("Allow", "kms:*", other));
        send("UpdateStack", root, template.replace(key, other), executionRole);
        assertEquals("UPDATE_COMPLETE", terminal());
        assertEquals(other, stored().getString("KmsKeyArn"));
    }

    private String key(String name) {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/" + name + "-" + suffix);
    }

    /** The schedule as the account's root reads it. */
    private JsonPath stored() {
        return given().header("Authorization", auth(account, "scheduler")).get("/schedules/" + stack).then()
                .statusCode(200).extract().jsonPath();
    }
}
