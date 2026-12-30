package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a stack's resource is made from the properties its type's schema names, by those names. The
 * provisioners here give the service's API every property of the template under the name the API has for it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationPropertySpellingIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PROJECT = """
            "Artifacts":{"Type":"NO_ARTIFACTS"},"ServiceRole":"%s",
            "Source":{"Type":"NO_SOURCE","BuildSpec":"version: 0.2"},"Environment":{"Type":"LINUX_CONTAINER",
            "ComputeType":"BUILD_GENERAL1_SMALL","Image":"aws/codebuild/standard:7.0"}""";
    private static final String PIPELINE = """
            "RoleArn":"%s","ArtifactStore":{"Type":"S3","Location":"artifacts"},"Stages":[
            {"Name":"Gate","Actions":[{"Name":"Gate","ActionTypeId":{"Category":"Approval","Owner":"AWS",
            "Provider":"Manual","Version":"1"}}]},
            {"Name":"Release","Actions":[{"Name":"Release","ActionTypeId":{"Category":"Approval","Owner":"AWS",
            "Provider":"Manual","Version":"1"}}]}]""";

    private static final String NAMES = """
            "Name":"own-%1$s" | -
            "name":"other-%1$s","Name":"own-%1$s" | name
            "Name":"own-%1$s","name":"other-%1$s" | name
            "name":"other-%1$s" | name
            """;

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", quoteCharacter = '\'', textBlock = NAMES)
    void aProjectHasTheNameTheCallerMayGive(String names, String refused) {
        String role = role("codebuild");
        createAs(caller(STACKS_ONLY, statement("Allow", "iam:PassRole", role), statement("Allow",
                "codebuild:CreateProject", "arn:aws:codebuild:us-east-1:" + account + ":project/own-*")),
                resource("AWS::CodeBuild::Project", names.formatted(suffix) + "," + PROJECT.formatted(role)), null);
        assertMade(refused);
        assertListed(refused, json("codebuild", "CodeBuild_20161006.ListProjects", "{}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", quoteCharacter = '\'', textBlock = NAMES)
    void aPipelineHasTheNameTheCallerMayGive(String names, String refused) {
        String role = role("codepipeline");
        createAs(caller(STACKS_ONLY, statement("Allow", "iam:PassRole", role), statement("Allow",
                "codepipeline:CreatePipeline", "arn:aws:codepipeline:us-east-1:" + account + ":own-*")),
                resource("AWS::CodePipeline::Pipeline", names.formatted(suffix) + ","
                        + PIPELINE.formatted(role)), null);
        assertMade(refused);
        assertListed(refused, json("codepipeline", "CodePipeline_20150709.ListPipelines", "{}"));
    }

    private void assertListed(String refused, String listed) {
        assertEquals(refused == null, listed.contains("own-" + suffix), listed);
        assertTrue(!listed.contains("other-" + suffix), listed);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", quoteCharacter = '\'', textBlock = """
            "Tags":[{"Key":"stage","Value":"dev"}] | -
            "Tags":[{"Key":"stage","Value":"dev"}],"tags":[{"key":"stage","value":"prod"}] | tags
            "Tags":[{"Key":"stage","Value":"dev","value":"prod"}] | value
            "tags":[{"key":"stage","value":"prod"}] | tags
            """)
    void aProjectHasTheTagsTheCallerMayGive(String tags, String refused) {
        String role = role("codebuild");
        createAs(caller(STACKS_ONLY, statement("Allow", "iam:PassRole", role), statement("Allow", "codebuild:*", "*"),
                """
                {"Effect":"Deny","Action":"codebuild:*","Resource":"*",
                 "Condition":{"StringEquals":{"aws:RequestTag/stage":"prod"}}}"""),
                resource("AWS::CodeBuild::Project", "\"Name\":\"tagged-" + suffix + "\"," + tags + ","
                        + PROJECT.formatted(role)), null);
        assertMade(refused);
        assertTrue(!json("codebuild", "CodeBuild_20161006.BatchGetProjects",
                "{\"names\":[\"tagged-" + suffix + "\"]}").contains("prod"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", quoteCharacter = '\'', textBlock = """
            "ContainerDefinitions":[{"Name":"c","Image":"i","Memory":128}] | -
            "ContainerDefinitions":[{"Name":"c","Image":"i","Memory":128,"Privileged":false,"privileged":true}] \
              | privileged
            "ContainerDefinitions":[{"Name":"c","Image":"i","Memory":128}],\
            "containerDefinitions":[{"name":"c","image":"i","memory":128,"privileged":true}] | containerDefinitions
            """)
    void aTaskDefinitionHasTheContainersTheCallerMayGive(String containers, String refused) {
        createAs(caller(STACKS_ONLY, statement("Allow", "ecs:*", "*"), """
                {"Effect":"Deny","Action":"ecs:*","Resource":"*",
                 "Condition":{"StringEquals":{"ecs:privileged":"true"}}}"""),
                resource("AWS::ECS::TaskDefinition", "\"Family\":\"fam-" + suffix + "\"," + containers), null);
        assertMade(refused);
        assertEquals(refused == null, json("ecs", "AmazonEC2ContainerServiceV20141113.ListTaskDefinitions", "{}")
                .contains("fam-" + suffix));
    }

    /** @param refused the name the stack is refused for, or null where it is made */
    private void assertMade(String refused) {
        String status = terminal();
        String events = stackEvents();
        if (refused == null) {
            assertEquals("CREATE_COMPLETE", status, events);
        } else {
            assertEquals("ROLLBACK_COMPLETE", status, events);
            assertTrue(events.contains("The type has no property " + refused + ","), events);
        }
    }

    private String role(String service) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", service + "-" + suffix,
                TRUST_EC2.replace("ec2.", service + "."), policyOf(statement("Allow", "logs:*", "*")));
    }

    private String json(String service, String target, String body) {
        return given().headers(Map.of("Authorization", auth(account, service), "X-Amz-Target", target))
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then().extract().asString();
    }
}
