package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A right that a stack update takes away is gone for the principal that had it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUpdateAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "222222222222";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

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

    /** A topic that a topic policy leaves, for another topic or with its resource, is back at the default policy. */
    @Test
    void anotherAccountLosesATopicThatItsTopicPolicyLeaves() {
        String publisher = userOfTheOtherAccount("sns:Publish");
        String template = """
                {"Resources":{"First":{"Type":"AWS::SNS::Topic"},"Second":{"Type":"AWS::SNS::Topic"}%s}}""";
        String policy = """
                ,"Policy":{"Type":"AWS::SNS::TopicPolicy","Properties":{"Topics":[{"Ref":"%s"}],"PolicyDocument":{
                  "Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                    "Action":"sns:Publish","Resource":"*"}]}}}""";
        CfnStackWaits.createStack(cloudFormation, stack,
                template.formatted(policy.formatted("First", OTHER_ACCOUNT)), "CREATE_COMPLETE");
        assertPublish(publisher, "First", 200);
        assertPublish(publisher, "Second", 403);

        CfnStackWaits.updateStack(cloudFormation, stack,
                template.formatted(policy.formatted("Second", OTHER_ACCOUNT)), "UPDATE_COMPLETE");
        assertPublish(publisher, "First", 403);
        assertPublish(publisher, "Second", 200);

        CfnStackWaits.updateStack(cloudFormation, stack, template.formatted(""), "UPDATE_COMPLETE");
        assertPublish(publisher, "First", 403);
        assertPublish(publisher, "Second", 403);
    }

    /** As above, of a template that stays, with a parameter that no longer names the topic. */
    @Test
    void anotherAccountLosesATopicThatAParameterNoLongerNames() {
        String publisher = userOfTheOtherAccount("sns:Publish");
        String parameter = "/" + stack + "/topic";
        String template = """
                {"Resources":{"First":{"Type":"AWS::SNS::Topic"},"Second":{"Type":"AWS::SNS::Topic"}%s}}""";
        String policy = """
                ,"Policy":{"Type":"AWS::SNS::TopicPolicy","Properties":{"Topics":["{{resolve:ssm:%s}}"],
                  "PolicyDocument":{"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                    "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sns:Publish","Resource":"*"}]}}}"""
                .formatted(parameter, OTHER_ACCOUNT);
        CfnStackWaits.createStack(cloudFormation, stack, template.formatted(""), "CREATE_COMPLETE");
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), "test", Region.US_EAST_1)) {
            ssm.putParameter(request -> request.name(parameter).type("String").value(id("First")));
            CfnStackWaits.updateStack(cloudFormation, stack, template.formatted(policy), "UPDATE_COMPLETE");
            assertPublish(publisher, "First", 200);
            assertPublish(publisher, "Second", 403);

            ssm.putParameter(request -> request.name(parameter).type("String").value(id("Second")).overwrite(true));
            CfnStackWaits.updateStack(cloudFormation, stack, template.formatted(policy), "UPDATE_COMPLETE");
            ssm.deleteParameter(request -> request.name(parameter));
        }

        assertPublish(publisher, "First", 403);
        assertPublish(publisher, "Second", 200);
    }

    private String userOfTheOtherAccount(String action) {
        String authorization = auth(OTHER_ACCOUNT, "iam");
        String name = EnforcementFixtures.uniqueName("caller-");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "inline",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", action, "*")));
        return accessKeyId;
    }

    private void assertPublish(String accessKeyId, String topic, int status) {
        Response response = EnforcementFixtures.query(endpoint.getPort(), auth(accessKeyId, "sns"), "Publish",
                "TopicArn", id(topic), "Message", "hello").extract().response();
        assertEquals(status, response.statusCode(), () -> topic + ": " + response.asString());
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
