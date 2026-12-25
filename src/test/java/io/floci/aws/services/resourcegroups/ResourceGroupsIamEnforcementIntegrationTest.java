package io.floci.aws.services.resourcegroups;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.Method;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ResourceGroupsIamEnforcementIntegrationTest {
    private static final String ACCOUNT = "111111111111";
    private static final List<String> PATHS = List.of("/groups", "/groups-list", "/get-group", "/get-group-query",
            "/get-group-configuration", "/update-group", "/update-group-query", "/put-group-configuration",
            "/delete-group", "/group-resources", "/ungroup-resources", "/list-group-resources", "/resources/search");
    private static final List<String> NAMING_NO_GROUP = List.of("/groups", "/groups-list", "/resources/search");
    private static final List<String> DEPRECATED_GROUP_NAME_PATHS = List.of("/get-group", "/get-group-query",
            "/update-group", "/update-group-query", "/delete-group", "/list-group-resources");
    private static final List<Method> ON_TAGS = List.of(Method.GET, Method.PUT, Method.PATCH);

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void explicitDenyAppliesToEveryManagementOperation() {
        String user = "rg-deny-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "deny", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"resource-groups:*","Resource":"*"}]}
                """);
        for (String path : PATHS) {
            call(key, path, Map.of()).statusCode(403).body("__type", equalTo("AccessDeniedException"));
        }
        for (Method method : ON_TAGS) {
            onTags(key, method, "arn:aws:resource-groups:us-east-1:" + ACCOUNT + ":group/any", Map.of())
                    .statusCode(403).body("__type", equalTo("AccessDeniedException"));
        }
    }

    @Test
    void createIsCheckedOnEveryResourceNotOnTheGroupSelectorsItIgnores() {
        String user = "rg-create-scope-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String name = "rg-secret-" + UUID.randomUUID();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"resource-groups:CreateGroup",
                    "Resource":"arn:aws:resource-groups:us-east-1:%s:group/allowed"}]}
                """.formatted(ACCOUNT));
        call(key, "/groups", "{\"Name\":\"" + name + "\",\"Group\":\"allowed\",\"GroupName\":\"allowed\","
                + "\"Configuration\":" + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(403);
        call(ACCOUNT, "/get-group", Map.of("Group", name)).statusCode(404);
    }

    @Test
    void groupScopedDenyAppliesToEveryOperationOnThatGroup() {
        // CreateGroup, ListGroups and SearchResources act on no resource type in the Service Reference, so a Deny
        // naming the group does not stop creating or listing it, as in AWS; every operation on the group the Deny
        // names, by its name or its ARN, is refused.
        String user = "rg-scoped-deny-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String name = "rg-scoped-" + UUID.randomUUID();
        String arn = "arn:aws:resource-groups:us-east-1:" + ACCOUNT + ":group/" + name;
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "deny", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"resource-groups:*","Resource":"%s"}]}
                """.formatted(arn));
        call(key, "/groups", "{\"Name\":\"" + name + "\",\"Configuration\":" + ResourceGroupsServiceTest.CONFIGURATION
                + "}").statusCode(200);
        try {
            for (String path : PATHS) {
                if (NAMING_NO_GROUP.contains(path)) {
                    continue;
                }
                call(key, path, Map.of("Group", name)).statusCode(403).body("__type", equalTo("AccessDeniedException"));
                call(key, path, Map.of("Group", arn)).statusCode(403).body("__type", equalTo("AccessDeniedException"));
            }
            for (Method method : ON_TAGS) {
                onTags(key, method, arn, Map.of()).statusCode(403).body("__type", equalTo("AccessDeniedException"));
            }
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", name)).statusCode(200);
        }
    }

    @Test
    void aDenyOnAGroupRefusesARequestNamingItByTheDeprecatedGroupName() {
        // botocore marks GroupName deprecated beside Group on six operations, and each still serves a request naming
        // its group by it, so that request is checked on the group's ARN as one naming it by Group is.
        String user = "rg-deprecated-deny-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String name = "rg-deprecated-" + UUID.randomUUID();
        String arn = "arn:aws:resource-groups:us-east-1:" + ACCOUNT + ":group/" + name;
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "deny", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"resource-groups:*","Resource":"%s"}]}
                """.formatted(arn));
        call(key, "/groups", "{\"Name\":\"" + name + "\",\"Configuration\":" + ResourceGroupsServiceTest.CONFIGURATION
                + "}").statusCode(200);
        try {
            for (String path : DEPRECATED_GROUP_NAME_PATHS) {
                call(key, path, Map.of("GroupName", name)).statusCode(403)
                        .body("__type", equalTo("AccessDeniedException"));
                call(key, path, Map.of("GroupName", arn)).statusCode(403)
                        .body("__type", equalTo("AccessDeniedException"));
                // A null Group is a member left out, so GroupName still names the group the request is checked on.
                call(key, path, "{\"Group\":null,\"GroupName\":\"" + name + "\"}").statusCode(403)
                        .body("__type", equalTo("AccessDeniedException"));
            }
            call(key, "/get-group", Map.of("GroupName", name + "-other")).statusCode(404);
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", name)).statusCode(200);
        }
    }

    @Test
    void aGrantOnAGroupAloneCoversARequestNamingItByTheDeprecatedGroupName() {
        String name = "rg-deprecated-" + UUID.randomUUID();
        String arn = "arn:aws:resource-groups:us-east-1:" + ACCOUNT + ":group/" + name;
        String user = "rg-deprecated-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"resource-groups:GetGroup","Resource":"%s"}]}
                """.formatted(arn));
        call(ACCOUNT, "/groups", "{\"Name\":\"" + name + "\",\"Configuration\":"
                + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        try {
            call(key, "/get-group", Map.of("GroupName", name)).statusCode(200);
            // A null Group is a member left out: the request is checked on the group GroupName names, and answered.
            call(key, "/get-group", "{\"Group\":null,\"GroupName\":\"" + name + "\"}").statusCode(200);
            call(key, "/get-group", "{\"Group\":null,\"GroupName\":\"" + name + "-other\"}").statusCode(403);
            call(key, "/get-group", Map.of("GroupName", name + "-other")).statusCode(403);
            call(key, "/delete-group", Map.of("GroupName", name)).statusCode(403);
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", name)).statusCode(200);
        }
    }

    @Test
    void anOperationWhoseModelHasNoGroupNameDoesNotReachTheGroupByIt() {
        // The group of GetGroupConfiguration, PutGroupConfiguration, GroupResources and UngroupResources is read
        // from Group alone, as the table checks it: GroupName is ignored, so under a Deny on the group no request
        // reaches it.
        String user = "rg-no-group-name-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String name = "rg-no-group-name-" + UUID.randomUUID();
        String arn = "arn:aws:resource-groups:us-east-1:" + ACCOUNT + ":group/" + name;
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "deny", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"resource-groups:*","Resource":"%s"}]}
                """.formatted(arn));
        call(ACCOUNT, "/groups", "{\"Name\":\"" + name + "\",\"Configuration\":"
                + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        try {
            String capacity = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":capacity-reservation/cr-00000000000000001";
            for (String selector : List.of(name, arn)) {
                call(key, "/get-group-configuration", Map.of("GroupName", selector)).statusCode(400)
                        .body("__type", equalTo("BadRequestException"));
                call(key, "/put-group-configuration", "{\"GroupName\":\"" + selector + "\",\"Configuration\":"
                        + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(400)
                        .body("__type", equalTo("BadRequestException"));
                call(key, "/group-resources", Map.of("GroupName", selector, "ResourceArns", List.of(capacity)))
                        .statusCode(400).body("__type", equalTo("BadRequestException"));
                call(key, "/ungroup-resources", Map.of("GroupName", selector, "ResourceArns", List.of(capacity)))
                        .statusCode(400).body("__type", equalTo("BadRequestException"));
            }
            call(key, "/get-group-configuration", Map.of("Group", name)).statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"));
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", name)).statusCode(200);
        }
    }

    @Test
    void aResourceTagConditionReadsTheTagsOfTheGroup() {
        String tagged = "rg-data-" + UUID.randomUUID();
        String other = "rg-web-" + UUID.randomUUID();
        for (String[] group : new String[][] {{tagged, "data"}, {other, "web"}}) {
            call(ACCOUNT, "/groups", "{\"Name\":\"" + group[0] + "\",\"Tags\":{\"team\":\"" + group[1] + "\"},"
                    + "\"Configuration\":" + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        }
        String user = "rg-tags-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"resource-groups:GetGroup","Resource":"*",
                    "Condition":{"StringEquals":{"aws:ResourceTag/team":"data"}}}]}
                """);
        try {
            call(key, "/get-group", Map.of("Group", tagged)).statusCode(200);
            call(key, "/get-group", Map.of("Group", other)).statusCode(403);
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", tagged)).statusCode(200);
            call(ACCOUNT, "/delete-group", Map.of("Group", other)).statusCode(200);
        }
    }

    @Test
    void listingRequiresAnAccountWideGrantAndIgnoresGroupSelectors() {
        String user = "rg-list-scope-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"resource-groups:ListGroups",
                   "Resource":"arn:aws:resource-groups:us-east-1:%s:group/allowed"}]}
                """.formatted(ACCOUNT));
        call(key, "/groups-list", Map.of("Group", "allowed")).statusCode(403);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"resource-groups:ListGroups","Resource":"*"}]}
                """);
        call(key, "/groups-list", Map.of("Group", "ignored")).statusCode(200);
    }

    @ParameterizedTest
    @CsvSource({"Group,false", "Group,true"})
    void aGroupScopedGrantAllowsOnlyThatGroup(String selector, boolean useArn) {
        String name = "rg-scoped-allow-" + UUID.randomUUID();
        String arn = "arn:aws:resource-groups:us-east-1:" + ACCOUNT + ":group/" + name;
        String user = "rg-scoped-allow-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"resource-groups:GetGroup","Resource":"%s"}]}
                """.formatted(arn));
        call(ACCOUNT, "/groups", "{\"Name\":\"" + name + "\",\"Configuration\":"
                + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        try {
            call(key, "/get-group", Map.of(selector, useArn ? arn : name)).statusCode(200);
            call(key, "/get-group", Map.of("Group", name + "-other")).statusCode(403);
            call(key, "/delete-group", Map.of("Group", name)).statusCode(403);
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", name)).statusCode(200);
        }
    }

    /**
     * A tag query is answered with the caller's own permission to read tagged resources: the API reference lists
     * tag:GetResources among the minimum permissions of ListGroupResources, and Resource Groups has no service role.
     * A capacity pool's stored members need the group's action alone.
     */
    @Test
    void aTagQueryGroupsResourcesNeedTheCallersTagReadAndAPoolsDoNot() {
        String user = "rg-tag-read-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String queried = "rg-queried-" + UUID.randomUUID();
        String pool = "rg-pool-" + UUID.randomUUID();
        call(ACCOUNT, "/groups", Map.of("Name", queried, "ResourceQuery", Map.of("Type", "TAG_FILTERS_1_0",
                "Query", "{\"TagFilters\":[{\"Key\":\"rg-tag-read\"}]}"))).statusCode(200);
        call(ACCOUNT, "/groups", "{\"Name\":\"" + pool + "\",\"Configuration\":"
                + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        try {
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"resource-groups:*","Resource":"*"}]}
                    """);
            call(key, "/list-group-resources", Map.of("Group", queried)).statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"));
            call(key, "/list-group-resources", Map.of("Group", pool)).statusCode(200);

            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":["resource-groups:*","tag:GetResources"],"Resource":"*"}]}
                    """);
            call(key, "/list-group-resources", Map.of("Group", queried)).statusCode(200);

            EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"*","Resource":"*"},
                      {"Effect":"Deny","Action":"tag:GetResources","Resource":"*"}]}
                    """);
            call(key, "/list-group-resources", Map.of("Group", queried)).statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"));
            call(key, "/list-group-resources", Map.of("Group", pool)).statusCode(200);
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", queried)).statusCode(200);
            call(ACCOUNT, "/delete-group", Map.of("Group", pool)).statusCode(200);
        }
    }

    /** The stack of a stack query is read with the caller's own rights on that stack, as its tagged resources are. */
    @Test
    void aStackQuerysResourcesNeedTheCallersRightsOnTheStack() {
        String user = "rg-stack-read-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String stack = "arn:aws:cloudformation:us-east-1:" + ACCOUNT + ":stack/" + user
                + "/0a0a0a0a-1111-2222-3333-444444444444";
        Map<String, String> query = Map.of("Type", "CLOUDFORMATION_STACK_1_0",
                "Query", "{\"StackIdentifier\":\"" + stack + "\"}");
        call(ACCOUNT, "/groups", Map.of("Name", user, "ResourceQuery", query)).statusCode(200);
        Map<String, Object> listing = Map.of("Group", user);
        Map<String, Object> search = Map.of("ResourceQuery", query);
        try {
            for (String granted : List.of("\"*\"", "[\"" + stack + "\"]")) {
                boolean both = granted.startsWith("[");
                EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"resource-groups:*","Resource":"*"},
                          {"Effect":"Allow","Action":%s,"Resource":%s}]}
                        """.formatted(both ? "[\"cloudformation:DescribeStacks\",\"cloudformation:ListStackResources\"]"
                        : "[\"cloudformation:DescribeStacks\",\"tag:GetResources\"]", granted));
                call(key, "/list-group-resources", listing).statusCode(both ? 200 : 403);
                ValidatableResponse searched = call(key, "/resources/search", search).statusCode(both ? 200 : 403);
                searched.body(both ? "QueryErrors[0].ErrorCode" : "__type",
                        equalTo(both ? "CLOUDFORMATION_STACK_NOT_EXISTING" : "AccessDeniedException"));
            }
        } finally {
            call(ACCOUNT, "/delete-group", listing).statusCode(200);
        }
    }

    @Test
    void aGrantToTagWithOneKeyAllowsNoOther() {
        String user = "rg-tagging-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String arn = "arn:aws:resource-groups:us-east-1:" + ACCOUNT + ":group/" + user;
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["resource-groups:Tag","resource-groups:Untag"],"Resource":"%s",
                    "Condition":{"ForAllValues:StringEquals":{"aws:TagKeys":["stage"]}}}]}
                """.formatted(arn));
        call(ACCOUNT, "/groups", "{\"Name\":\"" + user + "\",\"Tags\":{\"team\":\"web\"},\"Configuration\":"
                + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        try {
            onTags(key, Method.PUT, arn, Map.of("Tags", Map.of("team", "data"))).statusCode(403);
            onTags(key, Method.PATCH, arn, Map.of("Keys", List.of("team"))).statusCode(403);
            onTags(key, Method.PUT, arn, Map.of("Tags", Map.of("stage", "one"))).statusCode(200);
            onTags(key, Method.GET, arn, Map.of()).statusCode(403);
            onTags(ACCOUNT, Method.GET, arn, Map.of()).statusCode(200)
                    .body("Tags", equalTo(Map.of("team", "web", "stage", "one")));
            onTags(key, Method.PATCH, arn, Map.of("Keys", List.of("stage"))).statusCode(200);
        } finally {
            call(ACCOUNT, "/delete-group", Map.of("Group", user)).statusCode(200);
        }
    }

    @Test
    void allowedManagementOperationsStillReachTheirService() {
        String user = "rg-allow-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "allow", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"resource-groups:*","Resource":"*"}]}
                """);
        String name = "rg-allow-" + UUID.randomUUID();
        call(key, "/groups", "{\"Name\":\"" + name + "\",\"Configuration\":"
                + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        try {
            call(key, "/get-group", Map.of("Group", name)).statusCode(200);
            call(key, "/list-group-resources", Map.of("Group", name)).statusCode(200);
            call(key, "/groups-list", Map.of()).statusCode(200);
            call(key, "/group-resources", Map.of("Group", name, "ResourceArns",
                    new String[]{"arn:aws:ec2:us-east-1:" + ACCOUNT + ":capacity-reservation/cr-00000000000000001"}))
                    .statusCode(200).body("Failed[0].ErrorCode", equalTo("ResourceGroupsValidationException"));
        } finally {
            call(key, "/delete-group", Map.of("Group", name)).statusCode(200);
        }
    }

    private static ValidatableResponse onTags(String key, Method method, String arn, Map<String, ?> body) {
        return given().header("Authorization", auth(key, "resource-groups"))
                .contentType("application/json").body(body).pathParam("arn", arn)
                .request(method, "/resources/{arn}/tags").then();
    }

    private static ValidatableResponse call(String key, String path, Object body) {
        return given().header("Authorization", auth(key, "resource-groups"))
                .contentType("application/json").body(body).post(path).then();
    }
}
