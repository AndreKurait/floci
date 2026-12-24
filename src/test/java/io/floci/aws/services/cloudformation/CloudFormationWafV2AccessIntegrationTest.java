package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A stack makes and changes a web ACL or rule group only for a caller who may use the IP sets of its rules in it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationWafV2AccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String METRICS =
            "{\"SampledRequestsEnabled\":false,\"CloudWatchMetricsEnabled\":false,\"MetricName\":\"m\"}";

    @ParameterizedTest
    @ValueSource(strings = {"WebACL", "RuleGroup"})
    void theIpSetsOfItsRulesAreCheckedToo(String kind) {
        String set = ipSet();
        String owned = "arn:aws:wafv2:us-east-1:" + account + ":regional/" + kind.toLowerCase(Locale.ROOT) + "/" + suffix + "/*";
        String own = statement("Allow", "wafv2:*" + kind, owned);
        Map<String, String> onlyItsOwn = caller(STACKS_ONLY, own);
        Map<String, String> both = caller(STACKS_ONLY, own, statement("Allow", "wafv2:*" + kind, set));

        assertCreateRefused(onlyItsOwn, template(kind, set), "wafv2:Create" + kind + " on resource: " + set, set);
        deleteStack(root);

        deploy("CreateStack", onlyItsOwn, template(kind, null), "CREATE_COMPLETE");
        deploy("UpdateStack", onlyItsOwn, template(kind, set), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(
                "is not authorized to perform: wafv2:Update" + kind + " on resource: " + set));
        deploy("UpdateStack", both, template(kind, set), "UPDATE_COMPLETE");
        deleteStack(onlyItsOwn);
    }

    private String ipSet() {
        return given().contentType("application/x-amz-json-1.1").header("X-Amz-Target", "AWSWAF_20190729.CreateIPSet")
                .header("Authorization", auth(account, "wafv2")).body("""
                        {"Name": "%s", "Scope": "REGIONAL", "IPAddressVersion": "IPV4", "Addresses": []}"""
                        .formatted(suffix)).post("/").then().statusCode(200).extract().path("Summary.ARN");
    }

    private String template(String kind, String ipSet) {
        String rules = ipSet == null ? "" : """
                {"Name": "office", "Priority": 1, "Action": {"Allow": {}}, "VisibilityConfig": %s, "Statement":
                  {"NotStatement": {"Statement": {"IPSetReferenceStatement": {"Arn": "%s"}}}}}"""
                .formatted(METRICS, ipSet);
        return resource("AWS::WAFv2::" + kind, "\"Name\":\"" + suffix + "\",\"Scope\":\"REGIONAL\","
                + ("WebACL".equals(kind) ? "\"DefaultAction\":{\"Allow\":{}}," : "\"Capacity\":50,")
                + "\"VisibilityConfig\":" + METRICS + ",\"Rules\":[" + rules + "]");
    }
}
