package io.floci.aws.services.sqs;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Under IAM enforcement alone, the root of a queue owner's account that an organization's SCPs reach calls
 * {@code GetQueueUrl}, {@code GetQueueAttributes} and {@code SetQueueAttributes} past a queue policy that denies every
 * principal, the actions AWS's {@code SQSUnlockQueuePolicy} task leaves it for ("edit or delete an Amazon SQS
 * resource-based policy that denies all principals", IAM User Guide, "Tasks that require root user credentials"), and
 * an SCP that denies one of them refuses it that action alone, as it refuses the root anything.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SqsQueuePolicyOwnerRootScpIntegrationTest {

    /** Its own management account, so no other class under this profile meets this organization. */
    private static final String MANAGEMENT = "393939393937";
    private static final String[] UNLOCK_ACTIONS = {"GetQueueUrl", "GetQueueAttributes", "SetQueueAttributes"};

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final List<Runnable> detachments = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void removeWhatWasAttached() {
        for (Runnable detach : detachments.reversed()) {
            detach.run();
        }
        detachments.clear();
        organizations.cleanup();
    }

    // Catches: a queue policy that denies everyone leaving the root of a member account, which its SCPs reach, with
    // no way to repair it, or the root past an SCP of its organization.
    @Test
    void theOwnersRootCallsTheUnlockActionsPastADenyButNotPastAnScp() {
        String unitId = memberUnit();
        String account = organizations.createAccount(MANAGEMENT, "sqs-root@example.com", "sqs-root", unitId,
                rootId());
        String name = "policy-owner-root-" + System.nanoTime();
        String url = sqs(account, "CreateQueue", "{\"QueueName\":\"" + name + "\"}")
                .statusCode(200).extract().path("QueueUrl");
        String denyAll = "{\"QueueUrl\":\"" + url + "\",\"Attributes\":{\"Policy\":\"" + quoted(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                        + "\"Action\":\"sqs:*\",\"Resource\":\""
                        + EnforcementFixtures.queueArn("us-east-1", url) + "\"}]}") + "\"}}";
        String unlock = "{\"QueueUrl\":\"" + url + "\",\"Attributes\":{\"Policy\":\"\"}}";
        cleanup.register(() -> {
            sqs(account, "SetQueueAttributes", unlock);
            sqs(account, "DeleteQueue", "{\"QueueUrl\":\"" + url + "\"}").statusCode(200);
        });
        sqs(account, "SetQueueAttributes", denyAll).statusCode(200);
        String itself = "{\"QueueUrl\":\"" + url + "\",\"AttributeNames\":[\"Policy\"]}";
        String byName = "{\"QueueName\":\"" + name + "\"}";

        // The policy refuses the root what it names besides the three, and the root past it reads the policy.
        sqs(account, "SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"hello\"}")
                .statusCode(403).body("__type", equalTo("com.amazon.coral.service#AccessDeniedException"));
        sqs(account, "GetQueueUrl", byName).statusCode(200);
        sqs(account, "GetQueueAttributes", itself).statusCode(200).body(containsString("Deny"));
        sqs(account, "SetQueueAttributes", denyAll).statusCode(200);

        // An SCP denying one of the three refuses the root that action and leaves it the other two.
        for (String denied : UNLOCK_ACTIONS) {
            Runnable detach = attachScpDeny(unitId, "sqs:" + denied);
            sqsRoot(account, "GetQueueUrl", byName, "GetQueueUrl".equals(denied));
            sqsRoot(account, "GetQueueAttributes", itself, "GetQueueAttributes".equals(denied));
            sqsRoot(account, "SetQueueAttributes", denyAll, "SetQueueAttributes".equals(denied));
            detach.run();
        }

        sqs(account, "SetQueueAttributes", unlock).statusCode(200);
        sqs(account, "SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"hello\"}").statusCode(200);
    }

    /** {@code operation} as the root of {@code account}, refused by the SCP when {@code refused}, else allowed. */
    private void sqsRoot(String account, String operation, String body, boolean refused) {
        ValidatableResponse response = sqs(account, operation, body);
        if (refused) {
            response.statusCode(403).body("__type", equalTo("com.amazon.coral.service#AccessDeniedException"));
        } else {
            response.statusCode(200);
        }
    }

    private ValidatableResponse sqs(String account, String operation, String body) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(account, "sqs"))
                .header("X-Amz-Target", "AmazonSQS." + operation)
                .contentType("application/x-amz-json-1.0")
                .body(body)
                .post("/").then();
    }

    /** An organization with SCPs enabled on its root, and an OU under it. */
    private String memberUnit() {
        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        // A new root has no policy types enabled, and FullAWSAccess is already attached, so enabling them denies
        // nothing on its own.
        organizations.request(MANAGEMENT, "EnablePolicyType", "{\"RootId\":\"" + rootId()
                + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}").post("/").then().statusCode(200);
        return organizations.createOu(MANAGEMENT, rootId(), "workloads");
    }

    private String rootId() {
        return organizations.request(MANAGEMENT, "ListRoots", "{}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Roots[0].Id");
    }

    /** An SCP denying {@code action} on every resource, attached to the OU; the action that takes it off again. */
    private Runnable attachScpDeny(String unitId, String action) {
        String content = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
                + "\"Action\":\"" + action + "\",\"Resource\":\"*\"}]}";
        String policyId = organizations.request(MANAGEMENT, "CreatePolicy",
                "{\"Name\":\"deny-" + System.nanoTime() + "\",\"Type\":\"SERVICE_CONTROL_POLICY\","
                        + "\"Description\":\"deny " + action + "\",\"Content\":\"" + quoted(content) + "\"}")
                .post("/").then().statusCode(200).extract().jsonPath()
                .getString("Policy.PolicySummary.Id");
        organizations.request(MANAGEMENT, "AttachPolicy", "{\"PolicyId\":\"" + policyId
                + "\",\"TargetId\":\"" + unitId + "\"}").post("/").then().statusCode(200);
        Runnable detach = () -> {
            organizations.request(MANAGEMENT, "DetachPolicy", "{\"PolicyId\":\"" + policyId
                    + "\",\"TargetId\":\"" + unitId + "\"}").post("/");
            organizations.request(MANAGEMENT, "DeletePolicy",
                    "{\"PolicyId\":\"" + policyId + "\"}").post("/");
        };
        detachments.add(detach);
        return detach;
    }

    /** {@code json} escaped to stand inside a JSON string. */
    private static String quoted(String json) {
        return json.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
