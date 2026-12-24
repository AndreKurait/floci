package io.floci.aws.services.cloudformation;

import io.restassured.RestAssured;
import io.restassured.response.Response;

/** Templates with the users and groups of an identity store, and what the store has of them. */
final class IdentityStoreStacks {

    private static final String JSON = "application/x-amz-json-1.1";

    private IdentityStoreStacks() {
    }

    static String user(String store, String name, String attributes) {
        return """
                {"Type": "AWS::IdentityStore::User", "Properties": {"IdentityStoreId": "%s", "UserName": "%s"%s}}"""
                .formatted(store, name, attributes);
    }

    static String group(String store, String name, String attributes) {
        return """
                {"Type": "AWS::IdentityStore::Group", "Properties": {"IdentityStoreId": "%s", "DisplayName": "%s"%s}}"""
                .formatted(store, name, attributes);
    }

    /** {@code group} and {@code user} are JSON values of the IDs. */
    static String membership(String store, String group, String user) {
        return """
                {"Type": "AWS::IdentityStore::GroupMembership", "Properties": {"IdentityStoreId": "%s",
                  "GroupId": %s, "MemberId": {"UserId": %s}}}""".formatted(store, group, user);
    }

    static String only(String resource) {
        return "{\"Resources\": {\"R\": " + resource + "}, \"Outputs\": {\"R\": {\"Value\": {\"Ref\": \"R\"}}}}";
    }

    static Response call(String authorization, String action, String body) {
        return RestAssured.given().contentType(JSON).header("X-Amz-Target", "AWSIdentityStore." + action)
                .header("Authorization", authorization).body(body).post("/");
    }

    static boolean member(String authorization, String store, String group, String user) {
        return call(authorization, "IsMemberInGroups", """
                {"IdentityStoreId": "%s", "GroupIds": ["%s"], "MemberId": {"UserId": "%s"}}"""
                .formatted(store, group, user)).then().statusCode(200).extract().jsonPath()
                .getBoolean("Results[0].MembershipExists");
    }
}
