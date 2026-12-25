package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.WafV2Requests.waf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A stack's rule group and regex pattern set, and the web ACL that uses them, read back through the WAF API. */
@QuarkusTest
class CloudFormationWafV2RuleGroupIntegrationTest {

    private static final String CFN_AUTH = auth("test", "cloudformation");
    private static final String VISIBILITY = """
            "VisibilityConfig":{"SampledRequestsEnabled":true,"CloudWatchMetricsEnabled":true,"MetricName":"m"}""";
    private static final String BYTE_MATCH = """
            {"Name":"text","Priority":1,"Action":{"Block":{}},%s,"Statement":{"NotStatement":{"Statement":{
              "ByteMatchStatement":{"SearchString":"bad","FieldToMatch":{"UriPath":{}},
                "PositionalConstraint":"CONTAINS","TextTransformations":[{"Priority":0,"Type":"NONE"}]}}}}}""".formatted(VISIBILITY);
    private static final String ENCODED_BYTE_MATCH = BYTE_MATCH.replace("\"SearchString\":\"bad\"",
            "\"SearchStringBase64\":\"d29yc2U=\"");

    private final String suffix = Long.toString(System.nanoTime(), 36);
    private final String stack = "cfn-waf-group-" + suffix;
    private final String group = "group-" + suffix;
    private final String patterns = "patterns-" + suffix;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theGroupAndThePatternsFollowTheTemplate() {
        deploy("CreateStack", template(group, 50, "\"Description\":\"one\",", BYTE_MATCH, "\"^a\",\"^b\"", "old", ""),
                "CREATE_COMPLETE");
        XmlPath created = CfnRequests.describe(stack, CFN_AUTH);
        String groupId = output(created, "GroupId");
        String patternsId = output(created, "PatternsId");

        assertEquals(group + "|" + groupId + "|REGIONAL", output(created, "GroupRef"));
        assertEquals(patterns + "|" + patternsId + "|REGIONAL", output(created, "PatternsRef"));
        assertThat(output(created, "GroupLabels"), containsString(":rulegroup:" + group + ":"));
        get("RuleGroup", group, groupId).body("RuleGroup.ARN", equalTo(output(created, "GroupArn")))
                .body("RuleGroup.Capacity", equalTo(50)).body("RuleGroup.Description", equalTo("one"))
                .body("RuleGroup.Rules.Name", contains("patterns", "text"))
                .body("RuleGroup.Rules[0].Statement.RegexPatternSetReferenceStatement.ARN",
                        equalTo(output(created, "PatternsArn")))
                .body("RuleGroup.Rules[0].Statement.RegexPatternSetReferenceStatement.Arn", nullValue())
                .body("RuleGroup.Rules[1].Statement.NotStatement.Statement.ByteMatchStatement.SearchString",
                        equalTo("YmFk"));
        get("RegexPatternSet", patterns, patternsId)
                .body("RegexPatternSet.ARN", equalTo(output(created, "PatternsArn")))
                .body("RegexPatternSet.RegularExpressionList.RegexString", contains("^a", "^b"));
        tags(output(created, "GroupArn")).body("TagInfoForResource.TagList.Value", hasItem("old"));
        String acl = CfnRequests.physicalId(stack, "Acl", CFN_AUTH);
        get("WebACL", acl.split("\\|")[0], acl.split("\\|")[1])
                .body("WebACL.Rules[0].Statement.RuleGroupReferenceStatement.ARN",
                        equalTo(output(created, "GroupArn")));

        // The group keeps its capacity: WAF has no operation that changes it.
        deploy("UpdateStack", template(group, 80, "", ENCODED_BYTE_MATCH, "\"^c\"", "new", ""), "UPDATE_COMPLETE");
        XmlPath updated = CfnRequests.describe(stack, CFN_AUTH);
        assertEquals(output(created, "GroupRef"), output(updated, "GroupRef"));
        assertEquals(output(created, "PatternsRef"), output(updated, "PatternsRef"));
        get("RuleGroup", group, groupId).body("RuleGroup.Capacity", equalTo(50))
                .body("RuleGroup.Description", nullValue())
                .body("RuleGroup.Rules[1].Statement.NotStatement.Statement.ByteMatchStatement.SearchString",
                        equalTo("d29yc2U="));
        get("RegexPatternSet", patterns, patternsId)
                .body("RegexPatternSet.RegularExpressionList.RegexString", contains("^c"));
        tags(output(created, "GroupArn")).body("TagInfoForResource.TagList.Value", hasItem("new"))
                .body("TagInfoForResource.TagList.Value", not(hasItem("old")));

        String renamed = group + "-2";
        deploy("UpdateStack", template(renamed, 80, "", BYTE_MATCH, "\"^c\"", "new", ""), "UPDATE_COMPLETE");
        XmlPath replaced = CfnRequests.describe(stack, CFN_AUTH);
        assertNotEquals(groupId, output(replaced, "GroupId"));
        get("RuleGroup", renamed, output(replaced, "GroupId")).body("RuleGroup.Capacity", equalTo(80));
        list("RuleGroups").body("RuleGroups.Id", not(hasItem(groupId)));

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        list("RuleGroups").body("RuleGroups.Id", not(hasItem(output(replaced, "GroupId"))));
        list("RegexPatternSets").body("RegexPatternSets.Id", not(hasItem(patternsId)));
    }

    @Test
    void aFailedUpdateLeavesTheEarlierGroupAndPatterns() {
        String before = template(group, 50, "\"Description\":\"one\",", BYTE_MATCH, "\"^a\"", "old", "");
        deploy("CreateStack", before, "CREATE_COMPLETE");
        XmlPath created = CfnRequests.describe(stack, CFN_AUTH);

        deploy("UpdateStack", template(group, 50, "", ENCODED_BYTE_MATCH, "\"^c\"", "new",
                CfnStackWaits.failingResourceAfter("Group")), "UPDATE_ROLLBACK_COMPLETE");

        get("RuleGroup", group, output(created, "GroupId")).body("RuleGroup.Description", equalTo("one"))
                .body("RuleGroup.Rules[1].Statement.NotStatement.Statement.ByteMatchStatement.SearchString",
                        equalTo("YmFk"));
        get("RegexPatternSet", patterns, output(created, "PatternsId"))
                .body("RegexPatternSet.RegularExpressionList.RegexString", contains("^a"));
        tags(output(created, "GroupArn"))
                .body("TagInfoForResource.TagList.findAll { !it.Key.startsWith('aws:') }.Value", contains("old"));
        CfnStackWaits.deleteStack(stack, CFN_AUTH);
    }

    @Test
    void aGroupWithoutANameGetsOneAndOneWithoutACapacityIsRefused() {
        String unnamed = "{\"Resources\":{\"Group\":{\"Type\":\"AWS::WAFv2::RuleGroup\",\"Properties\":{"
                + "\"Scope\":\"REGIONAL\",\"MonetizationConfig\":{\"CurrencyMode\":\"TEST\"},%s" + VISIBILITY + "}}}}";
        deploy("CreateStack", unnamed.formatted("\"Capacity\":1,"), "CREATE_COMPLETE");
        String[] id = CfnRequests.physicalId(stack, "Group", CFN_AUTH).split("\\|");
        get("RuleGroup", id[0], id[1]).body("RuleGroup.Name", equalTo(id[0]))
                .body("RuleGroup.MonetizationConfig.CurrencyMode", equalTo("TEST"));
        CfnStackWaits.deleteStack(stack, CFN_AUTH);

        deploy("CreateStack", unnamed.formatted(""), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, CFN_AUTH),
                containsString("AWS::WAFv2::RuleGroup requires Capacity"));
        CfnStackWaits.deleteStack(stack, CFN_AUTH);
    }

    private String template(String name, int capacity, String description, String rule, String expressions, String tag,
                            String more) {
        return """
                {"Resources":{
                  "Patterns":{"Type":"AWS::WAFv2::RegexPatternSet","Properties":{"Name":"%1$s","Scope":"REGIONAL",
                    "RegularExpressionList":[%2$s]}},
                  "Group":{"Type":"AWS::WAFv2::RuleGroup","Properties":{"Name":"%3$s","Scope":"REGIONAL",
                    "Capacity":%4$d,%5$s%6$s,"Tags":[{"Key":"stage","Value":"%7$s"}],"Rules":[{"Name":"patterns","Priority":0,
                      "Action":{"Count":{}},%6$s,"Statement":{"RegexPatternSetReferenceStatement":{
                        "Arn":{"Fn::GetAtt":["Patterns","Arn"]},"FieldToMatch":{"UriPath":{}},
                        "TextTransformations":[{"Priority":0,"Type":"NONE"}]}}},%8$s]}},
                  "Acl":{"Type":"AWS::WAFv2::WebACL","Properties":{"Scope":"REGIONAL","DefaultAction":{"Allow":{}},%6$s,
                    "Rules":[{"Name":"group","Priority":0,"OverrideAction":{"None":{}},%6$s,"Statement":{
                      "RuleGroupReferenceStatement":{"Arn":{"Fn::GetAtt":["Group","Arn"]}}}}]}}%9$s},
                 "Outputs":{
                  "GroupRef":{"Value":{"Ref":"Group"}},"GroupId":{"Value":{"Fn::GetAtt":["Group","Id"]}},
                  "GroupArn":{"Value":{"Fn::GetAtt":["Group","Arn"]}},
                  "GroupLabels":{"Value":{"Fn::GetAtt":["Group","LabelNamespace"]}},
                  "PatternsRef":{"Value":{"Ref":"Patterns"}},"PatternsId":{"Value":{"Fn::GetAtt":["Patterns","Id"]}},
                  "PatternsArn":{"Value":{"Fn::GetAtt":["Patterns","Arn"]}}}}
                """.formatted(patterns, expressions, name, capacity, description, VISIBILITY, tag, rule, more);
    }

    private void deploy(String action, String template, String expected) {
        CfnRequests.deploy(action, stack, template, CFN_AUTH, expected);
    }

    private static String output(XmlPath described, String key) {
        return CfnRequests.output(described, key);
    }

    private static ValidatableResponse get(String kind, String name, String id) {
        return waf("Get" + kind, "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\",\"Id\":\"" + id + "\"}")
                .statusCode(200);
    }

    private static ValidatableResponse list(String kind) {
        return waf("List" + kind, "{\"Scope\":\"REGIONAL\"}").statusCode(200);
    }

    private static ValidatableResponse tags(String arn) {
        return waf("ListTagsForResource", "{\"ResourceARN\":\"" + arn + "\"}").statusCode(200);
    }
}
