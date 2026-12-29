package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambdaweb.LambdaWebRevisionKeyFixture;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.services.lambdaweb.LambdaWebRevisionKeyFixture.lambdaDecrypts;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The customer managed key of a stack's Web Function revision is used as who the stack acts as: its service role, or
 * the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLambdaWebKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String OWN = allow("lambda:*", "iam:PassRole");
    private static final List<String> NEEDED = List.of("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt");

    private final String bucket = EnforcementFixtures.uniqueName("cfn-web-key-");
    private final String function = EnforcementFixtures.uniqueName("cfn-web-");
    private String executionRole;

    @BeforeEach
    void createCodeAndRole() {
        LambdaWebRevisionKeyFixture.createCode(cleanup, port(), account, bucket);
        executionRole = EnforcementFixtures.createLambdaRole(cleanup, port(), account);
    }

    // Catches: a stack that makes a revision under a key neither its role nor its caller, or not Lambda, may use.
    @Test
    void aStacksRevisionUnderAKeyNeedsTheRightToUseTheKey() {
        String key = LambdaWebRevisionKeyFixture.createKey(account, lambdaDecrypts("aws:SourceAccount", account));
        for (String missing : NEEDED) {
            createAs(caller(STACKS_ONLY, OWN, statement("Allow",
                    NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key)), revision(key, 30), null);
            assertCreateFailed("is not authorized to perform: " + missing + " on resource: " + key);
        }
        String closed = LambdaWebRevisionKeyFixture.createKey(account);
        createAs(root, revision(closed, 30), null);
        assertCreateFailed("lambda.amazonaws.com is not authorized to perform: kms:Decrypt on resource: " + closed);

        createAs(root, revision(key, 30), serviceRole(EnforcementFixtures.uniqueName("web"),
                String.join(",", OWN, statement("Allow", NEEDED, key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(List.of(key), keys());
        deleteStack(root);
    }

    // Catches: an update that asks for the key of a revision it leaves as it was, or that replaces a revision under a
    // key it cannot use and loses the one before.
    @Test
    void anUpdateNeedsTheKeyOnlyForANewRevision() {
        String key = LambdaWebRevisionKeyFixture.createKey(account, lambdaDecrypts("aws:SourceAccount", account));
        deploy("CreateStack", root, revision(key, 30), "CREATE_COMPLETE");
        try (KmsClient kms = LambdaWebRevisionKeyFixture.kms(account, Region.US_EAST_1)) {
            kms.disableKey(disable -> disable.keyId(key));

            deploy("UpdateStack", caller(STACKS_ONLY, OWN), described(revision(key, 30)), "UPDATE_COMPLETE");
            assertEquals(List.of(key), keys());

            deploy("UpdateStack", root, revision(key, 45), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(reason(), containsString(key + " is disabled."));
            assertEquals(List.of(key), keys());

            kms.enableKey(enable -> enable.keyId(key));
        }
        deploy("UpdateStack", root, revision(key, 45), "UPDATE_COMPLETE");
        assertEquals(List.of(key), keys());
        deleteStack(root);
    }

    private void assertCreateFailed(String reason) {
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(reason(), containsString(reason));
        deleteStack(root);
        given().header("Authorization", auth(account, "lambda")).get("/2025-03-07/web-functions/" + function).then()
                .statusCode(404);
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private String revision(String key, int timeoutSeconds) {
        return """
                {"Resources": {
                  "Function": {"Type": "AWS::Lambda::WebFunction", "Properties": {"FunctionName": "%s"}},
                  "Revision": {"Type": "AWS::Lambda::WebFunctionRevision", "DependsOn": "Function", "Properties": {
                    "FunctionName": "%s", "KmsKeyArn": "%s",
                    "BuildConfig": {"CodeConfig": {"S3Object": {"Bucket": "%s", "Key": "%s"}},
                                    "RuntimeConfig": {"Runtime": "nodejs24.x"}},
                    "ServiceConfig": {"ExecutionRoleArn": "%s", "TimeoutSeconds": %d}}}}}"""
                .formatted(function, function, key, bucket, LambdaWebRevisionKeyFixture.CODE, executionRole,
                        timeoutSeconds);
    }

    /** {@code template} with a tag on the function, so that an update leaves the revision alone. */
    private static String described(String template) {
        return template.replace("\"}},\n  \"Revision\"",
                "\", \"Tags\": [{\"Key\": \"stage\", \"Value\": \"two\"}]}},\n  \"Revision\"");
    }

    /** The key of each of the function's revisions. */
    private List<String> keys() {
        String lambda = auth(account, "lambda");
        String revisions = "/2025-03-07/web-functions/" + function;
        List<String> ids = given().header("Authorization", lambda).contentType("application/json").body("{}")
                .post(revisions + "/list-revisions").then().statusCode(200).extract().path("revisions.revisionId");
        return ids.stream().map(id -> given().header("Authorization", lambda).get(revisions + "/revisions/" + id)
                .then().statusCode(200).extract().<String>path("kmsKeyArn")).toList();
    }
}
