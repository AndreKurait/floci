package io.floci.aws.services.codepipeline;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** Asking for an action type's jobs and updating it are checked on the action type the request's structure names. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodePipelineActionTypeIamIntegrationTest {

    private static final String ACCOUNT = "000000000493";
    private static final String ACTION_TYPES = "arn:aws:codepipeline:us-east-1:" + ACCOUNT + ":actiontype:Custom/Build/";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void anActionTypesJobsAndUpdateAreCheckedOnIt() {
        String mine = actionType();
        String other = actionType();
        String user = uniqueName("pipeline-worker");
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user).accessKeyId();

        policy(user, statement("Allow", "codepipeline:*", ACTION_TYPES + mine + "/1"));
        poll(caller, mine).statusCode(200);
        update(caller, mine, "mine").statusCode(200);
        refused(poll(caller, other), "codepipeline:PollForJobs", other);
        refused(update(caller, other, "theirs"), "codepipeline:UpdateActionType", other);

        policy(user, statement("Allow", "codepipeline:*", "*") + ","
                + statement("Deny", "codepipeline:*", ACTION_TYPES + mine + "/1"));
        poll(caller, other).statusCode(200);
        refused(poll(caller, mine), "codepipeline:PollForJobs", mine);
        refused(update(caller, mine, "again"), "codepipeline:UpdateActionType", mine);

        call(ACCOUNT, "GetActionType", id(mine)).statusCode(200).body("actionType.description", equalTo("mine"));
    }

    /** The provider of a custom build action type of the test's own. */
    private String actionType() {
        String provider = uniqueName("provider");
        call(ACCOUNT, "CreateCustomActionType", """
                {"category":"Build","provider":"%s","version":"1",
                 "inputArtifactDetails":{"minimumCount":0,"maximumCount":1},
                 "outputArtifactDetails":{"minimumCount":0,"maximumCount":1}}
                """.formatted(provider)).statusCode(200);
        cleanup.register(() -> call(ACCOUNT, "DeleteCustomActionType",
                "{\"category\":\"Build\",\"provider\":\"" + provider + "\",\"version\":\"1\"}"));
        return provider;
    }

    private ValidatableResponse poll(String principal, String provider) {
        return call(principal, "PollForJobs", "{\"actionTypeId\":" + id(provider) + "}");
    }

    private ValidatableResponse update(String principal, String provider, String description) {
        return call(principal, "UpdateActionType", """
                {"actionType":{"id":%s,"description":"%s",
                 "executor":{"type":"JobWorker","configuration":{"jobWorkerExecutorConfiguration":{}}},
                 "inputArtifactDetails":{"minimumCount":0,"maximumCount":1},
                 "outputArtifactDetails":{"minimumCount":0,"maximumCount":1}}}
                """.formatted(id(provider), description));
    }

    private static String id(String provider) {
        return "{\"category\":\"Build\",\"owner\":\"Custom\",\"provider\":\"" + provider + "\",\"version\":\"1\"}";
    }

    private static void refused(ValidatableResponse answer, String action, String provider) {
        answer.statusCode(400).body(containsString("AccessDeniedException")).body(containsString(action))
                .body(containsString(ACTION_TYPES + provider + "/1"));
    }

    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "pipeline",
                policyOf(statements));
    }

    private ValidatableResponse call(String principal, String operation, String body) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "CodePipeline_20150709." + operation)
                .header("Authorization", EnforcementFixtures.auth(principal, "codepipeline"))
                .body(body).post("/").then();
    }
}
