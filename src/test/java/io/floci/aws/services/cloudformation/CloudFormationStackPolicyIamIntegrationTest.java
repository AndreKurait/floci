package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * "To add a policy to an existing stack, you must have permission to the CloudFormation SetStackPolicy action"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/protect-stack-resources.html).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationStackPolicyIamIntegrationTest {

    private static final String ACCOUNT = "464646464646";
    private static final String ROOT = auth(ACCOUNT, "cloudformation");
    private static final String SET_STACK_POLICY = "cloudformation:SetStackPolicy";
    private static final String STACKS = "arn:aws:cloudformation:us-east-1:" + ACCOUNT + ":stack/";
    private static final String POLICY = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"Update:*\","
            + "\"Principal\":\"*\",\"Resource\":\"*\"}]}";
    private static final String STORED = "GetStackPolicyResponse.GetStackPolicyResult.StackPolicyBody";
    private static final String UPDATES = statement("Allow", List.of("cloudformation:CreateStack",
            "cloudformation:UpdateStack", "ssm:*"), "*");

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String stack = EnforcementFixtures.uniqueName("stack-policy-");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"StackPolicyBody", "StackPolicyURL", "StackPolicyDuringUpdateBody",
            "StackPolicyDuringUpdateURL"})
    void anUpdateThatGivesAPolicyNeedsTheActionThatSetsOne(String member) {
        create(ROOT);
        String value = member.endsWith("URL") ? "https://s3.us-east-1.amazonaws.com/" + stack + "/policy.json" : POLICY;

        update(caller(UPDATES), member, value).statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                .body("ErrorResponse.Error.Message", containsString(SET_STACK_POLICY + " on resource: " + STACKS
                        + stack + "/"));

        update(caller(UPDATES, statement("Allow", SET_STACK_POLICY, "*")), member, value)
                .body("ErrorResponse.Error.Code", not(equalTo("AccessDenied")));
        CfnStackWaits.awaitTerminal(stack, ROOT);
    }

    @Test
    void theActionIsNeededOnTheStackItself() {
        create(ROOT);

        update(caller(UPDATES, statement("Allow", SET_STACK_POLICY, STACKS + "other/*")), "StackPolicyBody", POLICY)
                .statusCode(403);
        assertStored(not(containsString("Statement")));

        update(caller(UPDATES, statement("Allow", SET_STACK_POLICY, STACKS + stack + "/*")), "StackPolicyBody", POLICY)
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", ROOT);
        assertStored(equalTo(POLICY));
    }

    /** The page speaks of a stack that is there, and the reference lists no such action for CreateStack. */
    @Test
    void aStackIsCreatedWithAPolicyAndUpdatedWithoutOneByWhoMaySetNone() {
        String caller = caller(UPDATES);
        create(caller, "StackPolicyBody", POLICY);

        CfnRequests.deploy("UpdateStack", stack, parameter("v2"), caller, "UPDATE_COMPLETE");
        assertStored(equalTo(POLICY));
    }

    /** The Authorization header of a user of the account who may do what the statements say. */
    private String caller(String... statements) {
        String name = EnforcementFixtures.uniqueName("stack-policy-caller-");
        String iam = auth(ACCOUNT, "iam");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), iam, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), iam, name, "inline",
                policyOf(String.join(",", statements)));
        return auth(key, "cloudformation");
    }

    private void create(String caller, String... member) {
        RequestSpecification request = CfnRequests.cfn("CreateStack", stack).header("Authorization", caller)
                .formParam("TemplateBody", parameter("v1"));
        if (member.length > 0) {
            request.formParam(member[0], member[1]);
        }
        request.when().post("/").then().statusCode(200);
        cleanup.register(() -> CfnRequests.cfn("DeleteStack", stack).header("Authorization", ROOT).when().post("/"));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", ROOT);
    }

    private ValidatableResponse update(String caller, String member, String policy) {
        return CfnRequests.cfn("UpdateStack", stack).header("Authorization", caller)
                .formParam("TemplateBody", parameter("v2")).formParam(member, policy)
                .when().post("/").then();
    }

    private void assertStored(Matcher<String> policy) {
        CfnRequests.cfn("GetStackPolicy", stack).header("Authorization", ROOT).when().post("/")
                .then().statusCode(200).body(STORED, policy);
    }

    private static String parameter(String value) {
        return "{\"Resources\":{\"Resource\":{\"Type\":\"AWS::SSM::Parameter\",\"Properties\":{\"Type\":\"String\","
                + "\"Value\":\"" + value + "\"}}}}";
    }
}
