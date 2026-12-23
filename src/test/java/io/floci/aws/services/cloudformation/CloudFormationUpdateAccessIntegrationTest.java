package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A right that a stack update takes away is gone for the principal that had it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUpdateAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private final String stack = "cfn-access-" + Long.toString(System.nanoTime(), 36);
    private CloudFormationClient cloudFormation;

    @TestHTTPResource
    URI endpoint;

    @BeforeEach
    void client() {
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
    }

    /** Through the SDK, since enforcement refuses an unsigned request. */
    @AfterEach
    void deleteTheStack() {
        CfnStackWaits.deleteStack(cloudFormation, stack);
        cloudFormation.close();
    }

    @Test
    void aRoleLosesWhatAManagedPolicyWithoutANameNoLongerAllows() {
        String template = """
                {"Resources":{
                  "Role":{"Type":"AWS::IAM::Role","Properties":{"AssumeRolePolicyDocument":{"Version":"2012-10-17","Statement":[
                    {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole"}]}}},
                  "Policy":{"Type":"AWS::IAM::ManagedPolicy","Properties":{"Roles":[{"Ref":"Role"}],"PolicyDocument":{
                    "Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*"}]}}}}}""";
        CfnStackWaits.createStack(cloudFormation, stack, template.formatted(ACCOUNT, "iam:ListUsers"), "CREATE_COMPLETE");
        Session session = EnforcementFixtures.assumeRole(endpoint.getPort(), ACCOUNT,
                "arn:aws:iam::" + ACCOUNT + ":role/" + id("Role"));
        assertAnswer(session, "ListUsers", 200);
        assertAnswer(session, "ListRoles", 403);

        CfnStackWaits.updateStack(cloudFormation, stack, template.formatted(ACCOUNT, "iam:ListRoles"), "UPDATE_COMPLETE");

        assertAnswer(session, "ListUsers", 403);
        assertAnswer(session, "ListRoles", 200);
    }

    private String id(String logicalId) {
        return cloudFormation.describeStackResource(request -> request.stackName(stack).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    private static void assertAnswer(Session session, String action, int status) {
        Response response = given().formParam("Action", action)
                .header("Authorization", auth(session.accessKeyId(), "iam"))
                .header("X-Amz-Security-Token", session.sessionToken())
                .when().post("/");
        assertEquals(status, response.statusCode(), () -> action + ": " + response.asString());
    }
}
