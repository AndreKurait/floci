package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack's {@code AWS::Scheduler::Schedule} has to name a role Scheduler can assume, with IAM enforcement on, as a
 * schedule made directly does: the resource fails with the reason Scheduler gives and the stack rolls back, so no
 * schedule is stored, and an update that fails so leaves the schedule as it was.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSchedulerRoleTrustIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String NOT_ASSUMABLE =
            "The execution role you provide must allow AWS EventBridge Scheduler to assume the role.";
    private static final String TRUST_SCHEDULER = TRUST_EC2.replace("ec2.", "scheduler.");

    private final String schedule = "cfn-sched-" + suffix;

    @Test
    void aStackNamingARoleSchedulerCannotAssumeRollsBackAndStoresNoSchedule() {
        String role = role("untrusting", TRUST_EC2);

        createAs(root, template(role, "rate(1 day)"), null);

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(NOT_ASSUMABLE));
        described().statusCode(404);
    }

    @Test
    void aStackNamingARoleSchedulerCanAssumeCreatesTheSchedule() {
        String role = role("trusting", TRUST_SCHEDULER);

        deploy("CreateStack", root, template(role, "rate(1 day)"), "CREATE_COMPLETE");

        described().statusCode(200).body("Target.RoleArn", equalTo(role));
    }

    @Test
    void anUpdateToARoleSchedulerCannotAssumeRollsBackAndKeepsTheSchedule() {
        String trusted = role("trusted", TRUST_SCHEDULER);
        String untrusting = role("untrusting", TRUST_EC2);
        deploy("CreateStack", root, template(trusted, "rate(1 day)"), "CREATE_COMPLETE");

        deploy("UpdateStack", root, template(untrusting, "rate(2 days)"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(NOT_ASSUMABLE));
        described().statusCode(200).body("Target.RoleArn", equalTo(trusted))
                .body("ScheduleExpression", equalTo("rate(1 day)"));
    }

    private String role(String name, String trust) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", name + "-" + suffix, trust, NOTHING);
    }

    private String template(String roleArn, String expression) {
        return resource("AWS::Scheduler::Schedule", "\"Name\":\"" + schedule + "\",\"State\":\"DISABLED\","
                + "\"ScheduleExpression\":\"" + expression + "\",\"FlexibleTimeWindow\":{\"Mode\":\"OFF\"},"
                + "\"Target\":{\"Arn\":\"arn:aws:sqs:us-east-1:" + account + ":queue-" + suffix
                + "\",\"RoleArn\":\"" + roleArn + "\"}");
    }

    private ValidatableResponse described() {
        return given().port(port()).header("Authorization", EnforcementFixtures.auth(account, "scheduler"))
                .when().get("/schedules/" + schedule).then();
    }
}
