package io.floci.aws.services.wafv2;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * AWS WAF's calls are checked on the web ACL, rule group, IP set or regex pattern set they name by its {@code Scope},
 * {@code Name} and {@code Id}, and on what the rules they give use.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WafV2ResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-1";
    /** The Region requests for the {@code CLOUDFRONT} scope go to. */
    private static final String EDGE = "us-east-1";
    private static final String METRICS = "{'SampledRequestsEnabled':false,'CloudWatchMetricsEnabled':false,"
            + "'MetricName':'m'}";
    private static final Map<String, String> GIVEN = Map.of(
            "WebACL", "'DefaultAction':{'Allow':{}},'VisibilityConfig':" + METRICS + ",'Rules':[RULES]",
            "RuleGroup", "'Capacity':50,'VisibilityConfig':" + METRICS + ",'Rules':[RULES]",
            "IPSet", "'IPAddressVersion':'IPV4','Addresses':['192.0.2.0/24']",
            "RegexPatternSet", "'RegularExpressionList':[{'RegexString':'a'}]");
    private static final String MATCHES = "'FieldToMatch':{'UriPath':{}},'TextTransformations':"
            + "[{'Priority':0,'Type':'NONE'}]";
    private static final String MANAGED = "{'ManagedRuleGroupStatement':{'VendorName':'AWS',"
            + "'Name':'AWSManagedRulesCommonRuleSet'MORE}}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = EnforcementFixtures.uniqueName("waf");
    private String caller;

    /** What a request names a resource by, and the ARN it has. */
    private record Held(String kind, String scope, String name, String id, String arn, String lockToken) {

        String named() {
            return "'Name':'" + name + "','Scope':'" + scope + "','Id':'" + id + "','LockToken':'" + lockToken + "'";
        }
    }

    @BeforeAll
    static void readAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createAUser() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam(), user).accessKeyId();
    }

    /** An Allow on the ARN of the one is enough for it alone, and a Deny on it holds for it alone. */
    @ParameterizedTest
    @CsvSource({"WebACL, REGIONAL", "WebACL, CLOUDFRONT", "RuleGroup, REGIONAL", "RuleGroup, CLOUDFRONT",
            "IPSet, REGIONAL", "IPSet, CLOUDFRONT", "RegexPatternSet, REGIONAL", "RegexPatternSet, CLOUDFRONT"})
    void aCallIsCheckedOnTheResourceItNames(String kind, String scope) {
        Held own = made(kind, scope, "blue", "");
        Held other = made(kind, scope, "red", "");
        for (String call : List.of("Get", "Update", "Delete")) {
            String action = "wafv2:" + call + kind;
            policy(statement("Allow", action, own.arn()));
            refused(call + kind, request(other), other.arn());
            allowed(call + kind, request(own));
        }
        Held kept = made(kind, scope, "blue", "");
        for (String call : List.of("Get", "Update", "Delete")) {
            policy(statement("Allow", "wafv2:*", "*"), statement("Deny", "wafv2:" + call + kind, kept.arn()));
            refused(call + kind, request(kept), kept.arn());
            allowed(call + kind, request(other));
        }
    }

    /** What is created has no ID yet, so a policy names it by the scope and name of the request. */
    @ParameterizedTest
    @CsvSource({"WebACL, REGIONAL", "WebACL, CLOUDFRONT", "RuleGroup, REGIONAL", "IPSet, CLOUDFRONT",
            "RegexPatternSet, REGIONAL"})
    void aCreateIsCheckedOnTheNameItGives(String kind, String scope) {
        String blue = EnforcementFixtures.uniqueName("blue");
        String red = EnforcementFixtures.uniqueName("red");
        String own = arn(kind, scope, blue, "*");
        policy(statement("Allow", "wafv2:Create" + kind, own));
        refused("Create" + kind, request(kind, scope, red, ""), arn(kind, scope, red, "*"));
        String elsewhere = "REGIONAL".equals(scope) ? "CLOUDFRONT" : "REGIONAL";
        refused("Create" + kind, request(kind, elsewhere, blue, ""), arn(kind, elsewhere, blue, "*"));
        policy(statement("Allow", "wafv2:*", "*"), statement("Deny", "wafv2:Create" + kind, own));
        refused("Create" + kind, request(kind, scope, blue, ""), own);
        policy(statement("Allow", "wafv2:Create" + kind, own));
        created(caller, kind, scope, blue, "");
    }

    /** What a rule uses is checked too, however deep in the rule's statement it stands. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            WebACL | IPSet | STATEMENT
            WebACL | IPSet | {'NotStatement':{'Statement':STATEMENT}}
            WebACL | IPSet | {'AndStatement':{'Statements':[GEO,{'OrStatement':{'Statements':[GEO,STATEMENT]}}]}}
            WebACL | IPSet | {'RateBasedStatement':{'Limit':100,'AggregateKeyType':'IP','ScopeDownStatement':STATEMENT}}
            WebACL | IPSet | {'ManagedRuleGroupStatement':{'VendorName':'AWS','Name':'AWSManagedRulesBotControlRuleSet',\
            'ScopeDownStatement':{'NotStatement':{'Statement':STATEMENT}}}}
            WebACL | RegexPatternSet | STATEMENT
            WebACL | RegexPatternSet | {'NotStatement':{'Statement':STATEMENT}}
            WebACL | RuleGroup | STATEMENT
            RuleGroup | IPSet | STATEMENT
            RuleGroup | RegexPatternSet | {'OrStatement':{'Statements':[GEO,STATEMENT]}}
            """)
    void whatARuleUsesIsCheckedToo(String kind, String used, String statement) {
        Held set = made(used, "REGIONAL", "set", "");
        String matches = "RegexPatternSet".equals(used) ? "," + MATCHES : "";
        String rules = rules(statement.replace("STATEMENT", "{'" + used + "ReferenceStatement':{'ARN':'" + set.arn()
                + "'" + matches + "}}").replace("GEO", "{'GeoMatchStatement':{'CountryCodes':['NL']}}"));
        String name = EnforcementFixtures.uniqueName("uses");
        String denied = statement("Deny", "*", set.arn());

        policy(statement("Allow", "wafv2:*", "*"), denied);
        refused("Create" + kind, request(kind, "REGIONAL", name, rules), set.arn());
        policy(statement("Allow", "wafv2:*", "*"));
        Held made = created(caller, kind, "REGIONAL", name, rules);

        policy(statement("Allow", "wafv2:*", "*"), denied);
        refused("Update" + kind, request(made, rules), set.arn());
        call(caller, "Update" + kind, request(made, "")).statusCode(200);
    }

    /** Its request names no managed rule set, so an Allow on one alone does not hold. */
    @Test
    void aManagedRuleGroupIsCheckedOnTheManagedRuleSetsOfTheScope() {
        String name = EnforcementFixtures.uniqueName("managed");
        String acl = statement("Allow", "wafv2:*WebACL", arn("WebACL", "REGIONAL", name, "*"));
        String sets = "arn:aws:wafv2:" + REGION + ":" + ACCOUNT + ":regional/managedruleset/*/*";
        String rules = rules(MANAGED.replace("MORE", ""));
        policy(acl);
        refused("CreateWebACL", request("WebACL", "REGIONAL", name, rules), sets);
        Held made = created(caller, "WebACL", "REGIONAL", name, "");
        refused("UpdateWebACL", request(made, rules), sets);
        policy(acl, statement("Allow", "wafv2:UpdateWebACL", sets.replace("regional", "global")));
        refused("UpdateWebACL", request(made, rules), sets);
        policy(acl, statement("Allow", "wafv2:UpdateWebACL", sets));
        call(caller, "UpdateWebACL", request(made, rules)).statusCode(200);
    }

    /**
     * The ones about its logging and its associations name a web ACL by its ARN, whoever manages the logging. An
     * association needs the load balancer's own permission as well.
     */
    @Test
    void aLoggingOrAssociationCallIsCheckedOnTheWebAclItGives() {
        String own = made("WebACL", "REGIONAL", "blue", "").arn();
        String other = made("WebACL", "REGIONAL", "red", "").arn();
        String balancer = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT + ":loadbalancer/app/"
                + EnforcementFixtures.uniqueName("lb") + "/0123456789abcdef";
        Map<String, String> requests = new LinkedHashMap<>();
        requests.put("PutLoggingConfiguration", "{'LoggingConfiguration':{'ResourceArn':'ACL','LogDestinationConfigs':"
                + "['arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/aws-waf-logs-x']}}");
        requests.put("GetLoggingConfiguration", "{'ResourceArn':'ACL','LogScope':'CUSTOMER'}");
        requests.put("DeleteLoggingConfiguration", "{'ResourceArn':'ACL','LogScope':'CUSTOMER'}");
        requests.put("AssociateWebACL", "{'WebACLArn':'ACL','ResourceArn':'" + balancer + "'}");
        requests.forEach((action, body) -> {
            policy(statement("Allow", "wafv2:" + action, own), statement("Allow", "wafv2:" + action, balancer),
                    statement("Allow", "elasticloadbalancing:SetWebAcl", balancer));
            refused(action, body.replace("ACL'", other + "'"), other);
            call(caller, action, body.replace("ACL'", own + "'")).statusCode(200);
            policy(statement("Allow", "wafv2:*", "*"), statement("Deny", "wafv2:" + action, own));
            refused(action, body.replace("ACL'", own + "'"), own);
        });
        policy(statement("Allow", "wafv2:*", "*"));
        call(caller, "AssociateWebACL", requests.get("AssociateWebACL").replace("ACL'", own + "'")).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("elasticloadbalancing:CreateWebACLAssociation on resource: " + balancer));
        policy(statement("Allow", "wafv2:*", "*"), statement("Deny", "wafv2:DisassociateWebACL", balancer));
        refused("DisassociateWebACL", "{'ResourceArn':'" + balancer + "'}", balancer);
        call(ACCOUNT, "DisassociateWebACL", "{'ResourceArn':'" + balancer + "'}").statusCode(200);
    }

    private static String rules(String statement) {
        String action = statement.startsWith("{'ManagedRuleGroup") || statement.startsWith("{'RuleGroup")
                ? "'OverrideAction':{'None':{}}" : "'Action':{'Block':{}}";
        return "{'Name':'r','Priority':1," + action + ",'VisibilityConfig':" + METRICS + ",'Statement':" + statement
                + "}";
    }

    private Held made(String kind, String scope, String prefix, String rules) {
        return created(ACCOUNT, kind, scope, EnforcementFixtures.uniqueName(prefix), rules);
    }

    private Held created(String accessKeyId, String kind, String scope, String name, String rules) {
        JsonPath made = call(accessKeyId, "Create" + kind, request(kind, scope, name, rules)).statusCode(200)
                .extract().jsonPath();
        Held held = new Held(kind, scope, name, made.getString("Summary.Id"), made.getString("Summary.ARN"),
                made.getString("Summary.LockToken"));
        cleanup.register(() -> {
            String lockToken = call(ACCOUNT, "Get" + kind, request(held)).extract().path("LockToken");
            call(ACCOUNT, "Delete" + kind, request(new Held(kind, scope, name, held.id(), held.arn(), lockToken)));
        });
        return held;
    }

    private static String request(Held held) {
        return request(held, "");
    }

    private static String request(Held held, String rules) {
        return "{" + held.named() + "," + GIVEN.get(held.kind()).replace("RULES", rules) + "}";
    }

    private static String request(String kind, String scope, String name, String rules) {
        return "{'Name':'" + name + "','Scope':'" + scope + "'," + GIVEN.get(kind).replace("RULES", rules) + "}";
    }

    private static String arn(String kind, String scope, String name, String id) {
        return "arn:aws:wafv2:" + ("REGIONAL".equals(scope) ? REGION + ":" + ACCOUNT + ":regional/"
                : EDGE + ":" + ACCOUNT + ":global/") + kind.toLowerCase(Locale.ROOT) + "/" + name + "/" + id;
    }

    private void policy(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam(), user, "waf",
                EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    /** Only that the caller may make the call is asked: another call may have changed the lock token. */
    private void allowed(String action, String body) {
        call(caller, action, body).body(not(containsString("not authorized")));
    }

    private void refused(String action, String body, String arn) {
        call(caller, action, body).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("is not authorized to perform: wafv2:" + action + " on resource: " + arn));
    }

    private static ValidatableResponse call(String accessKeyId, String action, String body) {
        String region = body.contains("'Scope':'CLOUDFRONT'") ? EDGE : REGION;
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSWAF_20190729." + action)
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, region, "wafv2"))
                .body(body.replace('\'', '"'))
                .when().post("/").then();
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }
}
