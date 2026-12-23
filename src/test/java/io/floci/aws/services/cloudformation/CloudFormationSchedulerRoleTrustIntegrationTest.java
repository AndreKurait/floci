package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack's {@code AWS::Scheduler::Schedule} has to name a role Scheduler can assume, with IAM enforcement on, as a
 * schedule made directly does: the resource fails with the reason Scheduler gives and the stack rolls back, so no
 * schedule is stored, and an update that fails so leaves the schedule as it was. A role that stopped trusting
 * Scheduler after the schedule was made does not keep the stack from pausing the schedule for a move to another
 * group, nor from putting it back when the update fails.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSchedulerRoleTrustIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String NOT_ASSUMABLE =
            "The execution role you provide must allow AWS EventBridge Scheduler to assume the role.";
    private static final String TRUST_SCHEDULER = TRUST_EC2.replace("ec2.", "scheduler.");

    private static final String LATER_FAILURE = ",\"Later\":{\"Type\":\"AWS::SecretsManager::Secret\","
            + "\"DependsOn\":\"Resource\",\"Properties\":{\"SecretString\":\"explicit\","
            + "\"GenerateSecretString\":{\"PasswordLength\":32}}}";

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

    @Test
    void aFailedUpdateGivesBackTheScheduleWhoseRoleLostItsTrust() {
        String former = role("former", TRUST_SCHEDULER);
        String replacement = role("replacement", TRUST_SCHEDULER);
        deploy("CreateStack", root, template(former, "rate(1 day)"), "CREATE_COMPLETE");
        setTrust(former, TRUST_EC2);

        deploy("UpdateStack", root, withLaterFailure(template(replacement, "rate(2 days)")),
                "UPDATE_ROLLBACK_COMPLETE");

        described().statusCode(200).body("Target.RoleArn", equalTo(former))
                .body("ScheduleExpression", equalTo("rate(1 day)"));
    }

    @Test
    void aMoveToAnotherGroupWithATrustedRoleCompletesAfterTheOldRoleLostItsTrust() {
        String former = role("former", TRUST_SCHEDULER);
        String replacement = role("replacement", TRUST_SCHEDULER);
        String moved = group("moved");
        deploy("CreateStack", root, template(former, "rate(1 day)"), "CREATE_COMPLETE");
        setTrust(former, TRUST_EC2);

        deploy("UpdateStack", root, template(replacement, "rate(1 day)", moved), "UPDATE_COMPLETE");

        described(moved).statusCode(200).body("Target.RoleArn", equalTo(replacement));
        described("default").statusCode(404);
    }

    private String role(String name, String trust) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", name + "-" + suffix, trust, NOTHING);
    }

    private void setTrust(String roleArn, String trust) {
        iam("UpdateAssumeRolePolicy", "RoleName", roleArn.substring(roleArn.lastIndexOf('/') + 1),
                "PolicyDocument", trust).statusCode(200);
    }

    /** A schedule group of the account, removed again after the test. */
    private String group(String name) {
        String group = name + "-" + suffix;
        scheduler().contentType("application/json").body("{}").when().post("/schedule-groups/" + group).then()
                .statusCode(200);
        cleanup.register(() -> scheduler().when().delete("/schedule-groups/" + group));
        return group;
    }

    /** {@code template} with a resource after its schedule that cannot be created, so the stack update rolls back. */
    private static String withLaterFailure(String template) {
        return template.substring(0, template.length() - 2) + LATER_FAILURE + "}}";
    }

    private String template(String roleArn, String expression) {
        return template(roleArn, expression, null);
    }

    private String template(String roleArn, String expression, String group) {
        String groupName = group == null ? "" : "\"GroupName\":\"" + group + "\",";
        return resource("AWS::Scheduler::Schedule", groupName + "\"Name\":\"" + schedule + "\",\"State\":\"DISABLED\","
                + "\"ScheduleExpression\":\"" + expression + "\",\"FlexibleTimeWindow\":{\"Mode\":\"OFF\"},"
                + "\"Target\":{\"Arn\":\"arn:aws:sqs:us-east-1:" + account + ":queue-" + suffix
                + "\",\"RoleArn\":\"" + roleArn + "\"}");
    }

    private ValidatableResponse described() {
        return described("default");
    }

    private ValidatableResponse described(String group) {
        return scheduler().queryParam("groupName", group).when().get("/schedules/" + schedule).then();
    }

    private RequestSpecification scheduler() {
        return given().port(port()).header("Authorization", EnforcementFixtures.auth(account, "scheduler"));
    }
}
