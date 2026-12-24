package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.Owner;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack changes the stored query of its name, and gives a remediation a role, only as its caller may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationConfigQueryIamIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void aStoredQueryIsAskedForByItsName() {
        String queries = "arn:aws:config:us-east-1:" + account + ":stored-query/";
        String put = "config:PutStoredQuery";
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", put, queries + "other/*")), query("one"), put,
                "stored-query/mine/");
        deleteStack(root);
        Map<String, String> caller = caller(STACKS_ONLY, statement("Allow", put, queries + "mine/*"));
        deploy("CreateStack", caller, query("one"), "CREATE_COMPLETE");
        String arn;
        try (ConfigClient config = AwsTestClients.create(ConfigClient.builder(), account, Region.US_EAST_1)) {
            arn = config.getStoredQuery(request -> request.queryName("mine")).storedQuery().queryArn();
        }
        updateRefused(caller(STACKS_ONLY, allow(put), statement("Deny", put, arn)), query("two"), put);
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", put, arn)), query("two"), "UPDATE_COMPLETE");

        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: config:DeleteStoredQuery"));
        deleteStack(caller(STACKS_ONLY, statement("Allow", "config:DeleteStoredQuery", arn)));
    }

    @Test
    void aRemediationNeedsTheRightToPassTheRoleItRunsWith() {
        try (ConfigClient config = AwsTestClients.create(ConfigClient.builder(), account, Region.US_EAST_1)) {
            config.putConfigRule(request -> request.configRule(rule -> rule.configRuleName("stopped").source(
                    source -> source.owner(Owner.AWS).sourceIdentifier("EC2_STOPPED_INSTANCE"))));
        }
        String role = "arn:aws:iam::" + account + ":role/automation";
        iam("CreateRole", "RoleName", "automation", "AssumeRolePolicyDocument", TRUST_EC2.replace("ec2.", "ssm."))
                .statusCode(200);
        String template = resource("AWS::Config::RemediationConfiguration", """
                "ConfigRuleName": "stopped", "TargetType": "SSM_DOCUMENT", "TargetId": "AWS-RestartEC2Instance",
                "Parameters": {"AutomationAssumeRole": {"StaticValue": {"Values": ["%s"]}}}""".formatted(role));
        String put = allow("config:PutRemediationConfigurations");
        assertCreateRefused(caller(STACKS_ONLY, put), template, "iam:PassRole", "role/automation");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", "iam:PassRole", role)), template,
                "config:PutRemediationConfigurations", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, put, statement("Allow", "iam:PassRole", role)), template,
                "CREATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, allow("config:DeleteRemediationConfiguration")));
    }

    @Test
    void aRemediationIsAskedForByTheArnItsRuleHasItUnder() {
        String put = "config:PutRemediationConfigurations";
        String delete = "config:DeleteRemediationConfiguration";
        try (ConfigClient config = AwsTestClients.create(ConfigClient.builder(), account, Region.US_EAST_1)) {
            config.putConfigRule(request -> request.configRule(rule -> rule.configRuleName("remedied").source(
                    source -> source.owner(Owner.AWS).sourceIdentifier("EC2_STOPPED_INSTANCE"))));
            deploy("CreateStack", caller(STACKS_ONLY, allow(put)), remediation("1"), "CREATE_COMPLETE");
            String arn = config.describeRemediationConfigurations(request -> request.configRuleNames("remedied"))
                    .remediationConfigurations().getFirst().arn();

            updateRefused(caller(STACKS_ONLY, allow(put), statement("Deny", put, arn)), remediation("2"), put);
            deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", put, arn)), remediation("2"),
                    "UPDATE_COMPLETE");

            cfn("DeleteStack", caller(STACKS_ONLY, allow(delete), statement("Deny", delete, arn))).when().post("/")
                    .then().statusCode(200);
            assertEquals("DELETE_FAILED", terminal());
            assertThat(stackEvents(), containsString("is not authorized to perform: " + delete));
            deleteStack(caller(STACKS_ONLY, statement("Allow", delete, arn)));
        }
    }

    private static String remediation(String version) {
        return resource("AWS::Config::RemediationConfiguration", "\"ConfigRuleName\": \"remedied\", \"TargetType\": "
                + "\"SSM_DOCUMENT\", \"TargetId\": \"AWS-RestartEC2Instance\", \"TargetVersion\": \"" + version + "\"");
    }

    private static String query(String type) {
        return resource("AWS::Config::StoredQuery", "\"QueryName\": \"mine\", \"QueryExpression\": \"SELECT " + type
                + "\"");
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }
}
