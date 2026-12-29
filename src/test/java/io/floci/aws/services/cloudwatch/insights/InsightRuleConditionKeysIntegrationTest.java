package io.floci.aws.services.cloudwatch.insights;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * The policies of the CloudWatch user guide's page on condition keys for Contributor Insights, which say the log groups
 * a rule may name.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class InsightRuleConditionKeysIntegrationTest {

    private static final String ACCOUNT = "868799000005";
    private static final ObjectMapper MAPPER = JsonMapper.shared();
    private static final String ARN = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:";
    /** "for the log group named AllowedLogGroup and log groups with names that start with AllowedWildCard" */
    private static final String CERTAIN = """
            {"Effect": "Allow", "Action": "cloudwatch:PutInsightRule",
             "Resource": "arn:aws:cloudwatch:*:*:insight-rule/*", "Condition": {"ForAllValues:StringLike": {
               "cloudwatch:requestInsightRuleLogGroups": ["AllowedLogGroup", "AllowedWildcard*"]}}}""";

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aRuleIsMadeForTheLogGroupsItsPolicyNamesAlone() {
        String caller = caller(CERTAIN);

        put(caller, named("AllowedLogGroup", "AllowedWildcard-1", "AllowedWildcard*")).statusCode(200);
        refused(put(caller, named("AllowedLogGroup", "other")), 400);
        refused(put(caller, named("Allowed*")), 400);
        query(caller, named("AllowedLogGroup")).statusCode(200);
        refused(query(caller, named("other")), 403);
    }

    @Test
    void aRuleIsMadeForAnyLogGroupButTheOneItsPolicyDenies() {
        String caller = caller(statement("Allow", "cloudwatch:PutInsightRule", "*"), """
                {"Effect": "Deny", "Action": "cloudwatch:PutInsightRule", "Resource": "*",
                 "Condition": {"ForAllValues:StringEqualsIgnoreCase": {
                   "cloudwatch:requestInsightRuleLogGroups": ["/test/alpine/ExplicitlyDeniedLogGroup"]}}}""");

        put(caller, named("/test/alpine/other")).statusCode(200);
        refused(put(caller, named("/test/alpine/explicitlydeniedloggroup")), 400);
    }

    /** "The following policy denies creation of rules that target log groups with /production/ in the ARN path." */
    @Test
    void aRuleThatGivesArnsIsCheckedOnThem() {
        String caller = caller(statement("Allow", "cloudwatch:PutInsightRule", "*"), """
                {"Effect": "Deny", "Action": "cloudwatch:PutInsightRule", "Resource": "*",
                 "Condition": {"ForAnyValue:StringLike": {
                   "cloudwatch:requestInsightRuleLogGroupARNs": ["arn:aws:logs:*:*:log-group:*/production/*"]}}}""");

        put(caller, definition("LogGroupARNs", ARN + "/test/a")).statusCode(200);
        refused(put(caller, definition("LogGroupARNs", ARN + "/test/a", ARN + "/app/production/a")), 400);
        put(caller, named("/app/production/a")).statusCode(200);
    }

    @Test
    void aStackMakesAndChangesARuleForTheLogGroupsItsPolicyNamesAlone() {
        String authorization = auth(user(CERTAIN, statement("Allow", "cloudformation:*", "*"),
                statement("Allow", "cloudwatch:DeleteInsightRules", "*")), "cloudformation");
        String refused = EnforcementFixtures.uniqueName("rule-other-");
        String made = EnforcementFixtures.uniqueName("rule-");
        for (String stack : new String[] {refused, made}) {
            cleanup.register(() -> CfnStackWaits.deleteStack(stack, auth(ACCOUNT, "cloudformation")));
        }

        CfnRequests.deploy("CreateStack", refused, template(refused, named("other")), authorization,
                "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(refused, authorization),
                containsString("is not authorized to perform: cloudwatch:PutInsightRule"));

        CfnRequests.deploy("CreateStack", made, template(made, named("AllowedLogGroup")), authorization,
                "CREATE_COMPLETE");
        CfnRequests.deploy("UpdateStack", made, template(made, named("AllowedWildcard-1")), authorization,
                "UPDATE_COMPLETE");
        CfnRequests.deploy("UpdateStack", made, template(made, named("other")), authorization,
                "UPDATE_ROLLBACK_COMPLETE");
    }

    private static String named(String... groups) {
        return definition("LogGroupNames", groups);
    }

    private static String definition(String list, String... groups) {
        ObjectNode rule = (ObjectNode) MAPPER.readTree("""
                {"Schema": {"Name": "CloudWatchLogRule", "Version": 1}, "LogFormat": "JSON", "AggregateOn": "Count",
                 "Contribution": {"Keys": ["$.client"], "Filters": []}}""");
        rule.set(list, MAPPER.valueToTree(List.of(groups)));
        return rule.toString();
    }

    private static String template(String name, String definition) {
        ObjectNode template = MAPPER.createObjectNode();
        template.putObject("Resources").putObject("Rule").put("Type", "AWS::CloudWatch::InsightRule")
                .putObject("Properties").put("RuleName", name).put("RuleState", "DISABLED").put("RuleBody", definition);
        return template.toString();
    }

    private ValidatableResponse put(String authorization, String definition) {
        String body = MAPPER.createObjectNode().put("RuleName", "keys").put("RuleState", "DISABLED")
                .put("RuleDefinition", definition).toString();
        return given().header("Authorization", authorization)
                .header("X-Amz-Target", "GraniteServiceVersion20100801.PutInsightRule")
                .contentType("application/x-amz-json-1.0").body(body).post("/").then();
    }

    private ValidatableResponse query(String authorization, String definition) {
        return EnforcementFixtures.query(baseUri.getPort(), authorization, "PutInsightRule", "RuleName", "keys",
                "RuleState", "DISABLED", "RuleDefinition", definition);
    }

    private static void refused(ValidatableResponse response, int status) {
        response.statusCode(status).body(containsString("is not authorized to perform: cloudwatch:PutInsightRule"));
    }

    private String caller(String... statements) {
        cleanup.register(() -> EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "monitoring"),
                "DeleteInsightRules", "RuleNames.member.1", "keys"));
        return auth(user(statements), "monitoring");
    }

    /** The access key of a new user with {@code statements}. */
    private String user(String... statements) {
        String name = EnforcementFixtures.uniqueName("insight-keys-");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "inline",
                policyOf(String.join(",", statements)));
        return key;
    }
}
