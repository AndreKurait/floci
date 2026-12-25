package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** With IAM enforcement on, only who may make the resource is told before it is made that its name is taken. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationNameConflictAccessIntegrationTest extends CloudFormationEnforcementFixture {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', textBlock = """
        AWS::Logs::LogGroup | logs:CreateLogGroup | "LogGroupName":"taken"
        AWS::IAM::Group | iam:CreateGroup | "GroupName":"taken"
        """)
    void aTakenNameIsToldToWhoMayMakeTheResource(String type, String action, String properties) {
        String template = resource(type, properties);
        String owner = stack + "-owner";
        CfnRequests.deploy("CreateStack", owner, template, root.get("Authorization"),
                "CREATE_COMPLETE", "CAPABILITY_NAMED_IAM");
        cleanup.register(() -> CfnRequests.cfn("DeleteStack", owner).headers(root).when().post("/"));
        String finding = "Resource of type &apos;" + type + "&apos; with identifier &apos;taken&apos; already exists.";

        assertCreateRefused(caller(STACKS_ONLY), template, action, "taken");
        assertThat(events(), not(containsString("VALIDATION_ERROR")));
        assertThat(events(), not(containsString("already exists")));
        deleteStack(root);

        createAs(caller(STACKS_ONLY, allow(action)), template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(events(), containsString("<ValidationStatusReason>" + finding + "</ValidationStatusReason>"));
        assertThat(stackEvents(), not(containsString("<LogicalResourceId>Resource</LogicalResourceId>")));
    }

    private String events() {
        return cfn("DescribeEvents", root).when().post("/").then().statusCode(200).extract().asString();
    }
}
