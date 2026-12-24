package io.floci.aws.services.cloudformation;

import io.restassured.path.json.JsonPath;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;

/** Templates of Security Hub in an organization whose management account administers it, and direct reads of it. */
final class SecurityHubStacks {

    private SecurityHubStacks() {
    }

    /** An organization, Security Hub on in its management account, and the resources {@code more}. */
    static String organization(String hub, String more) {
        return """
                {"Resources": {
                  "Organization": {"Type": "AWS::Organizations::Organization", "Properties": {"FeatureSet": "ALL"}},
                  "Hub": {"Type": "AWS::SecurityHub::Hub", "Properties": {"EnableDefaultStandards": false %s}}%s},
                 "Outputs": {"Hub": {"Value": {"Ref": "Hub"}},
                   "Root": {"Value": {"Fn::GetAtt": ["Organization", "RootId"]}}}}""".formatted(hub, more);
    }

    static String administrator(String account) {
        return """
                "Administrator": {"Type": "AWS::SecurityHub::DelegatedAdmin", "DependsOn": ["Organization", "Hub"],
                  "Properties": {"AdminAccountId": "%s"}}""".formatted(account);
    }

    static String only(String name, String resource) {
        return "{\"Resources\": {\"" + name + "\": " + resource + "}}";
    }

    static String configuration(String type, boolean enable) {
        return """
                {"Type": "AWS::SecurityHub::OrganizationConfiguration", "Properties": {"AutoEnable": %s,
                  "AutoEnableStandards": "NONE", "ConfigurationType": "%s"}}""".formatted(enable, type);
    }

    static String association(String root, String policy) {
        return """
                {"Type": "AWS::SecurityHub::PolicyAssociation", "Properties": {
                  "TargetType": "ROOT", "TargetId": %s, "ConfigurationPolicyId": %s}}""".formatted(root, policy);
    }

    static JsonPath get(String account, String encodedPath) {
        return given().urlEncodingEnabled(false).header("Authorization", auth(account, "securityhub"))
                .get(encodedPath).then().statusCode(200)
                .extract().jsonPath();
    }

    static JsonPath post(String account, String path, String body) {
        return given().header("Authorization", auth(account, "securityhub")).contentType("application/json")
                .body(body).post(path).then().statusCode(200).extract().jsonPath();
    }
}
