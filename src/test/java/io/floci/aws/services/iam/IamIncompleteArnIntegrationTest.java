package io.floci.aws.services.iam;

import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.equalTo;

/**
 * An ARN that leaves out fields, as {@code arn:aws:sqs}, in the policies of a user: it stands for everything its
 * fields leave open in an identity-based policy, and an inline session policy may not have one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamIncompleteArnIntegrationTest {

    private static final String ACCOUNT = "727272727274";
    private static final String QUEUE = "incomplete-arn-queue";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("incomplete-arn", ACCOUNT);

    @ParameterizedTest
    @CsvSource({"arn:aws:sqs, 200", "arn:aws:sqs:us-east-1, 200", "arn:aws:sqs:us-east-1:727272727274, 200",
            "arn:aws:sqs:eu-west-1, 403", "arn:aws:sqs:us-east-1:838383838385, 403", "arn:aws:sns, 403"})
    void anAllowReachesWhatTheFieldsLeaveOpen(String arn, int status) {
        findQueue(userWith(statement("Allow", "sqs:GetQueueUrl", arn)), status);
    }

    @ParameterizedTest
    @CsvSource({"arn:aws:sqs, 403", "arn:aws:sqs:us-east-1, 403", "arn:aws:sqs:eu-west-1, 200"})
    void aDenyReachesItToo(String arn, int status) {
        findQueue(userWith(statement("Allow", "*", "*") + "," + statement("Deny", "sqs:GetQueueUrl", arn)), status);
    }

    @ParameterizedTest
    @CsvSource({"Allow, 403", "Deny, 200"})
    void notResourceSparesIt(String effect, int status) {
        String others = statement(effect, "sqs:*", "arn:aws:sqs").replace("\"Resource\"", "\"NotResource\"");
        findQueue(userWith("Allow".equals(effect) ? others : statement("Allow", "*", "*") + "," + others), status);
    }

    @Test
    void aPolicyOfAStackIsReadTheSame() {
        String user = uniqueName("incomplete-arn");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();

        stack.create("""
                {"Resources": {"Policy": {"Type": "AWS::IAM::UserPolicy", "Properties": {
                  "UserName": "%s", "PolicyName": "queues", "PolicyDocument": %s}}}}"""
                .formatted(user, policyOf(statement("Allow", "sqs:GetQueueUrl", "arn:aws:sqs"))));

        findQueue(key, 200);
    }

    @Test
    void aPermissionsBoundaryLimitsTheUserToIt() {
        String limited = userWith(statement("Allow", "*", "*"));
        findQueue(limited, 200);

        for (String service : new String[] {"sns", "sqs"}) {
            String boundary = managedPolicy(statement("Allow", "*", "arn:aws:" + service));
            String user = uniqueName("incomplete-arn");
            String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                    .accessKeyId();
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "all",
                    policyOf(statement("Allow", "*", "*")));
            iam("PutUserPermissionsBoundary", "UserName", user, "PermissionsBoundary", boundary);
            cleanup.register(() -> iam("DeleteUserPermissionsBoundary", "UserName", user));

            findQueue(key, "sqs".equals(service) ? 200 : 403);
        }
    }

    @Test
    void anInlineSessionPolicyMayNotHaveOne() {
        String key = userWith(statement("Allow", "*", "*"));
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                uniqueName("incomplete-arn"), policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + ACCOUNT
                        + "\"},\"Action\":\"sts:AssumeRole\"}"), policyOf(statement("Allow", "*", "*")));
        String policy = policyOf(statement("Allow", "sqs:*", "arn:aws:sqs"));

        assertRefused(key, "The following resources are invalid. They must be either '*' or an arn pattern: "
                + "arn:aws:sqs", "AssumeRole", "RoleArn", role, "RoleSessionName", "incomplete", "Policy", policy);
        assertRefused(key, "The following resources are invalid : arn:aws:sqs", "GetFederationToken", "Name",
                "incomplete", "Policy", policy);
    }

    private void assertRefused(String key, String message, String operation, String... params) {
        EnforcementFixtures.query(baseUri.getPort(), auth(key, "sts"), operation, params).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("MalformedPolicyDocument"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    /** The access key of a new user with an inline policy of {@code statements}. */
    private String userWith(String statements) {
        String user = uniqueName("incomplete-arn");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "inline",
                policyOf(statements));
        return key;
    }

    private String managedPolicy(String statements) {
        String arn = EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "CreatePolicy", "PolicyName",
                        uniqueName("incomplete-arn"), "PolicyDocument", policyOf(statements))
                .statusCode(200).extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), arn));
        return arn;
    }

    private void iam(String action, String... params) {
        EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), action, params).statusCode(200);
    }

    private void findQueue(String accessKeyId, int status) {
        String name = uniqueName(QUEUE);
        EnforcementFixtures.createQueue(cleanup, baseUri.getPort(), auth(ACCOUNT, "sqs"), name);
        EnforcementFixtures.query(baseUri.getPort(), auth(accessKeyId, "sqs"), "GetQueueUrl", "QueueName", name)
                .statusCode(status);
    }
}
