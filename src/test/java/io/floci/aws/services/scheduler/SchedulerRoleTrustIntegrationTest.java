package io.floci.aws.services.scheduler;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.concurrent.atomic.AtomicLong;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/**
 * With IAM enforcement on, a schedule has to name an execution role that Scheduler can assume for the schedule's group,
 * and a create, or an update that changes the role, naming another is refused with a
 * {@code ValidationException} before anything is stored, as on AWS. An update that keeps the role is not asked
 * about it. The role's trust policy is the one the delivery of the schedule is checked against again.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SchedulerRoleTrustIntegrationTest {

    private static final String NOT_ASSUMABLE =
            "The execution role you provide must allow AWS EventBridge Scheduler to assume the role.";
    private static final String NOTHING_ALLOWED = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final AtomicLong ACCOUNTS = new AtomicLong(868800000000L);

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());
    private final String suffix = Long.toString(System.nanoTime(), 36);

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aCreateNamingARoleThatDoesNotExistIsRefusedAndStoresNothing() {
        String name = "missing-role-" + suffix;

        create(name, null, "arn:aws:iam::" + account + ":role/not-there-" + suffix, "rate(1 day)")
                .statusCode(400).header("x-amzn-ErrorType", startsWith("ValidationException:"))
                .body("Message", equalTo(NOT_ASSUMABLE));

        get(name, null).statusCode(404);
    }

    @Test
    void aCreateNamingARoleThatDoesNotTrustSchedulerIsRefusedAndStoresNothing() {
        String name = "untrusting-" + suffix;
        String role = role("untrusting", trust("ecs-tasks.amazonaws.com", null));

        create(name, null, role, "rate(1 day)").statusCode(400).body("Message", equalTo(NOT_ASSUMABLE));

        get(name, null).statusCode(404);
    }

    @Test
    void aCreateNamingARoleThatTrustsSchedulerIsAccepted() {
        String name = "trusting-" + suffix;
        String role = role("trusting", trust("scheduler.amazonaws.com", null));

        create(name, null, role, "rate(1 day)").statusCode(200);

        get(name, null).statusCode(200).body("Target.RoleArn", equalTo(role));
    }

    @Test
    void anUpdateToARoleSchedulerCannotAssumeIsRefusedAndChangesNothing() {
        String name = "kept-" + suffix;
        String trusted = role("kept", trust("scheduler.amazonaws.com", null));
        String untrusting = role("other", trust("ecs-tasks.amazonaws.com", null));
        create(name, null, trusted, "rate(1 day)").statusCode(200);

        update(name, null, untrusting, "rate(2 days)").statusCode(400).body("Message", equalTo(NOT_ASSUMABLE));

        get(name, null).statusCode(200).body("Target.RoleArn", equalTo(trusted))
                .body("ScheduleExpression", equalTo("rate(1 day)"));
    }

    @Test
    void anUpdateToARoleSchedulerCanAssumeIsAccepted() {
        String name = "moved-" + suffix;
        String first = role("first", trust("scheduler.amazonaws.com", null));
        String second = role("second", trust("scheduler.amazonaws.com", null));
        create(name, null, first, "rate(1 day)").statusCode(200);

        update(name, null, second, "rate(2 days)").statusCode(200);

        get(name, null).statusCode(200).body("Target.RoleArn", equalTo(second))
                .body("ScheduleExpression", equalTo("rate(2 days)"));
    }

    @Test
    void anUpdateThatKeepsTheRoleIsAcceptedAfterTheRoleWasDeleted() {
        String name = "dangling-" + suffix;
        String role = role("dangling", trust("scheduler.amazonaws.com", null));
        create(name, null, role, "rate(1 day)").statusCode(200);
        EnforcementFixtures.removeRole(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"),
                role.substring(role.lastIndexOf('/') + 1));

        update(name, null, role, "rate(2 days)").statusCode(200);

        get(name, null).statusCode(200).body("Target.RoleArn", equalTo(role))
                .body("ScheduleExpression", equalTo("rate(2 days)"));
        update(name, null, "arn:aws:iam::" + account + ":role/not-there-" + suffix, "rate(3 days)")
                .statusCode(400).body("Message", equalTo(NOT_ASSUMABLE));
    }

    @Test
    void aDenyOnOneGroupsArnWinsOverAnAccountWideAllowForThatGroupOnly() {
        String denied = group("denied");
        String open = group("open");
        String role = role("denying", trust("scheduler.amazonaws.com", "{\"StringEquals\":{\"aws:SourceAccount\":\""
                + account + "\"}}", groupArn(denied)));

        create("in-denied-" + suffix, denied, role, "rate(1 day)").statusCode(400)
                .body("Message", equalTo(NOT_ASSUMABLE));
        get("in-denied-" + suffix, denied).statusCode(404);
        create("in-open-" + suffix, open, role, "rate(1 day)").statusCode(200);

        setTrust(role, trust("scheduler.amazonaws.com", "{\"StringEquals\":{\"aws:SourceAccount\":\"" + account
                + "\"}}"));

        create("in-denied-" + suffix, denied, role, "rate(1 day)").statusCode(200);
    }

    @Test
    void aRoleTrustingTheDefaultGroupOnlyIsRefusedForAScheduleInANamedGroup() {
        String named = group("named");
        String role = role("default-only", trust("scheduler.amazonaws.com",
                "{\"StringEquals\":{\"aws:SourceArn\":\"" + groupArn("default") + "\"}}"));

        create("in-default-" + suffix, null, role, "rate(1 day)").statusCode(200);
        create("in-named-" + suffix, named, role, "rate(1 day)").statusCode(400)
                .body("Message", equalTo(NOT_ASSUMABLE));
        get("in-named-" + suffix, named).statusCode(404);

        setTrust(role, trust("scheduler.amazonaws.com", "{\"StringEquals\":{\"aws:SourceArn\":[\""
                + groupArn("default") + "\",\"" + groupArn(named) + "\"]}}"));

        create("in-named-" + suffix, named, role, "rate(1 day)").statusCode(200);
    }

    private String role(String name, String trust) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", name + "-" + suffix, trust,
                NOTHING_ALLOWED);
    }

    private void setTrust(String roleArn, String trust) {
        EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"),
                "UpdateAssumeRolePolicy", "RoleName", roleArn.substring(roleArn.lastIndexOf('/') + 1),
                "PolicyDocument", trust).statusCode(200);
    }

    /** A schedule group of this test's account, removed again after the test. */
    private String group(String name) {
        String group = name + "-" + suffix;
        scheduler().contentType("application/json").body("{}").when().post("/schedule-groups/" + group).then()
                .statusCode(200);
        cleanup.register(() -> scheduler().when().delete("/schedule-groups/" + group));
        return group;
    }

    private String groupArn(String group) {
        return "arn:aws:scheduler:us-east-1:" + account + ":schedule-group/" + group;
    }

    private ValidatableResponse create(String name, String group, String roleArn, String expression) {
        ValidatableResponse response = scheduler().contentType("application/json")
                .body(body(group, roleArn, expression)).when().post("/schedules/" + name).then();
        cleanup.register(() -> scheduler().queryParam("groupName", group == null ? "default" : group).when()
                .delete("/schedules/" + name));
        return response;
    }

    private ValidatableResponse update(String name, String group, String roleArn, String expression) {
        return scheduler().contentType("application/json").body(body(group, roleArn, expression)).when()
                .put("/schedules/" + name).then();
    }

    private ValidatableResponse get(String name, String group) {
        RequestSpecification request = scheduler();
        if (group != null) {
            request = request.queryParam("groupName", group);
        }
        return request.when().get("/schedules/" + name).then();
    }

    private RequestSpecification scheduler() {
        return given().port(baseUri.getPort()).header("Authorization",
                EnforcementFixtures.auth(account, "scheduler"));
    }

    private String body(String group, String roleArn, String expression) {
        return "{\"ScheduleExpression\":\"" + expression + "\",\"State\":\"DISABLED\","
                + "\"FlexibleTimeWindow\":{\"Mode\":\"OFF\"},"
                + (group == null ? "" : "\"GroupName\":\"" + group + "\",")
                + "\"Target\":{\"Arn\":\"arn:aws:sqs:us-east-1:" + account + ":queue-" + suffix
                + "\",\"RoleArn\":\"" + roleArn + "\"}}";
    }

    /** A trust policy letting {@code service} assume the role, under {@code condition} when there is one. */
    private static String trust(String service, String condition) {
        return trust(service, condition, null);
    }

    /** As {@link #trust(String, String)}, and refusing it the schedule group of {@code deniedGroupArn}. */
    private static String trust(String service, String condition, String deniedGroupArn) {
        String denied = deniedGroupArn == null ? "" : ",{\"Effect\":\"Deny\",\"Principal\":{\"Service\":\"" + service
                + "\"},\"Action\":\"sts:AssumeRole\",\"Condition\":{\"ArnEquals\":{\"aws:SourceArn\":\""
                + deniedGroupArn + "\"}}}";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\""
                + service + "\"},\"Action\":\"sts:AssumeRole\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}" + denied + "]}";
    }
}
