package io.floci.aws.services.elasticache;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A condition on {@code aws:ResourceTag} reads the tags ElastiCache keeps on a user and a parameter group, types the
 * request-resources table gives resource-tag keys: a caller allowed {@code elasticache:DeleteUser} and
 * {@code elasticache:DeleteCacheParameterGroup} only on resources tagged {@code team=blue} deletes the blue one and is
 * refused the red one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElastiCacheResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aUserIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = team + "-" + suffix();
            query("CreateUser", admin).formParam("UserId", id).formParam("UserName", id)
                    .formParam("Engine", "redis").formParam("AccessString", "on ~* +@all")
                    .formParam("AuthenticationMode.Type", "password")
                    .formParam("AuthenticationMode.Passwords.member.1", "password-0123456789")
                    .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                    .when().post("/").then().statusCode(200);
            cleanup.register(() -> query("DeleteUser", admin).formParam("UserId", id).when().post("/"));
            ids[i] = id;
        }
        String caller = auth(blueOnly("elasticache:DeleteUser").accessKeyId(), REGION, "elasticache");
        query("DeleteUser", caller).formParam("UserId", ids[1]).when().post("/").then()
                .statusCode(403).body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: elasticache:DeleteUser"));
        query("DeleteUser", caller).formParam("UserId", ids[0]).when().post("/").then().statusCode(200);
    }

    @Test
    void aParameterGroupIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String[] names = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String name = team + "-" + suffix();
            query("CreateCacheParameterGroup", admin).formParam("CacheParameterGroupName", name)
                    .formParam("CacheParameterGroupFamily", "redis7").formParam("Description", "tags")
                    .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                    .when().post("/").then().statusCode(200);
            cleanup.register(() -> query("DeleteCacheParameterGroup", admin)
                    .formParam("CacheParameterGroupName", name).when().post("/"));
            names[i] = name;
        }
        String caller = auth(blueOnly("elasticache:DeleteCacheParameterGroup").accessKeyId(), REGION, "elasticache");
        query("DeleteCacheParameterGroup", caller).formParam("CacheParameterGroupName", names[1]).when().post("/")
                .then().statusCode(403).body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: elasticache:DeleteCacheParameterGroup"));
        query("DeleteCacheParameterGroup", caller).formParam("CacheParameterGroupName", names[0]).when().post("/")
                .then().statusCode(200);
    }

    /**
     * A user is its own Region's, so a request signed for another Region neither changes nor deletes it: a caller denied
     * both on the user's ARN gets no way round that by asking there.
     */
    @Test
    void aUserIsNotReachedFromAnotherRegion() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String id = "red-" + suffix();
        query("CreateUser", admin).formParam("UserId", id).formParam("UserName", id)
                .formParam("Engine", "redis").formParam("AccessString", "on ~* +@all")
                .formParam("AuthenticationMode.Type", "password")
                .formParam("AuthenticationMode.Passwords.member.1", "password-0123456789")
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> query("DeleteUser", admin).formParam("UserId", id).when().post("/"));
        String name = "tags-" + suffix();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "not-the-user", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"elasticache:*","Resource":"*"},
                {"Effect":"Deny","Action":"elasticache:*",
                 "Resource":"arn:aws:elasticache:%s:%s:user:%s"}]}""".formatted(REGION, ACCOUNT, id));

        for (String action : List.of("ModifyUser", "DeleteUser")) {
            query(action, auth(user.accessKeyId(), REGION, "elasticache")).formParam("UserId", id)
                    .formParam("AccessString", "off").when().post("/").then().statusCode(403);
            query(action, auth(user.accessKeyId(), "eu-west-1", "elasticache")).formParam("UserId", id)
                    .formParam("AccessString", "off").when().post("/").then()
                    .statusCode(404).body(containsString("<Code>UserNotFound</Code>"));
        }
        query("DescribeUsers", admin).formParam("UserId", id).when().post("/").then().statusCode(200)
                .body(containsString("<AccessString>on ~* +@all</AccessString>"));
    }

    /**
     * ElastiCache reads a user group's id in lower case, whatever case a request spells it in, and IAM checks the group
     * it finds: a caller allowed {@code elasticache:DeleteUserGroup} only on groups tagged {@code team=blue} deletes
     * the blue one named in upper case and is refused the red one.
     */
    @Test
    void aUserGroupSpelledInAnotherCaseIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = team + "-" + suffix();
            query("CreateUserGroup", admin).formParam("UserGroupId", id).formParam("Engine", "redis")
                    .formParam("UserIds.member.1", "default")
                    .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                    .when().post("/").then().statusCode(200);
            cleanup.register(() -> query("DeleteUserGroup", admin).formParam("UserGroupId", id).when().post("/"));
            ids[i] = id;
        }
        String caller = auth(blueOnly("elasticache:DeleteUserGroup").accessKeyId(), REGION, "elasticache");
        query("DeleteUserGroup", caller).formParam("UserGroupId", ids[1].toUpperCase(Locale.ROOT)).when().post("/")
                .then().statusCode(403).body(containsString("not authorized to perform: elasticache:DeleteUserGroup"));
        query("DeleteUserGroup", caller).formParam("UserGroupId", ids[0].toUpperCase(Locale.ROOT)).when().post("/")
                .then().statusCode(200);
    }

    /** The tag calls name their resource by its ARN alone, so a Deny on that ARN or on its tags holds for each. */
    @Test
    void aTagCallIsCheckedOnTheResourceItNames() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        List<String> arns = new ArrayList<>();
        for (String team : List.of("blue", "red", "green")) {
            String name = team + "-" + suffix();
            query("CreateCacheParameterGroup", admin).formParam("CacheParameterGroupName", name)
                    .formParam("CacheParameterGroupFamily", "redis7").formParam("Description", "tags")
                    .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                    .when().post("/").then().statusCode(200);
            cleanup.register(() -> query("DeleteCacheParameterGroup", admin)
                    .formParam("CacheParameterGroupName", name).when().post("/"));
            arns.add("arn:aws:elasticache:" + REGION + ":" + ACCOUNT + ":parametergroup:" + name);
        }
        String name = "tags-" + suffix();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "not-red-or-green", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"elasticache:*","Resource":"*"},
                {"Effect":"Deny","Action":"elasticache:*","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/team":"red"}}},
                {"Effect":"Deny","Action":"elasticache:*","Resource":"%s"}]}""".formatted(arns.get(2)));
        String caller = auth(user.accessKeyId(), REGION, "elasticache");

        for (String action : List.of("AddTagsToResource", "ListTagsForResource", "RemoveTagsFromResource")) {
            assertEquals(List.of(200, 403, 403), arns.stream()
                    .map(arn -> tagCall(action, caller, arn).statusCode()).toList(), action);
        }
        for (String arn : arns.subList(1, 3)) {
            tagCall("ListTagsForResource", admin, arn).then().statusCode(200)
                    .body(containsString("<Key>team</Key>")).body(not(containsString("<Key>added</Key>")));
        }
    }

    /** Floci keeps the letters of a name, so one with capitals is checked as the resource stored under it. */
    @ParameterizedTest
    @CsvSource({"user, UserId, User", "parametergroup, CacheParameterGroupName, CacheParameterGroup",
            "subnetgroup, CacheSubnetGroupName, CacheSubnetGroup"})
    void aNameWithCapitalsIsCheckedAsTheResourceStoredUnderIt(String type, String member, String kind) {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String name = "Named-" + suffix();
        // The same name in lower case is another resource, which the Deny does not cover.
        String other = name.toLowerCase(Locale.ROOT);
        for (String id : List.of(name, other)) {
            RequestSpecification create = query("Create" + kind, admin).formParam(member, id);
            switch (type) {
                case "user" -> create.formParam("UserName", id).formParam("Engine", "redis")
                        .formParam("AccessString", "on ~* +@all")
                        .formParam("AuthenticationMode.Type", "no-password-required");
                case "parametergroup" -> create.formParam("CacheParameterGroupFamily", "redis7")
                        .formParam("Description", "named");
                default -> create.formParam("CacheSubnetGroupDescription", "named")
                        .formParam("SubnetIds.SubnetIdentifier.1", subnet());
            }
            create.when().post("/").then().statusCode(200);
            cleanup.register(() -> query("Delete" + kind, admin).formParam(member, id).when().post("/"));
        }
        String user = "tags-" + suffix();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "all-but-one", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"elasticache:*","Resource":"*"},
                {"Effect":"Deny","Action":"elasticache:*",
                 "Resource":"arn:aws:elasticache:%s:%s:%s:%s"}]}""".formatted(REGION, ACCOUNT, type, name));
        String caller = auth(credentials.accessKeyId(), REGION, "elasticache");

        for (String action : List.of("Describe" + kind + "s", "Delete" + kind)) {
            assertEquals(List.of(403, 200), Stream.of(name, other)
                    .map(id -> query(action, caller).formParam(member, id).when().post("/").statusCode()).toList(),
                    action);
        }
        query("Describe" + kind + "s", admin).formParam(member, name).when().post("/").then().statusCode(200)
                .body(containsString(name));
    }

    private String subnet() {
        return given().port(endpoint.getPort()).header("Authorization", auth(ACCOUNT, REGION, "ec2"))
                .formParam("Action", "DescribeSubnets").formParam("Version", "2016-11-15").when().post("/")
                .then().statusCode(200).extract().path("DescribeSubnetsResponse.subnetSet.item[0].subnetId");
    }

    private Response tagCall(String action, String authorization, String arn) {
        RequestSpecification request = query(action, authorization).formParam("ResourceName", arn);
        return switch (action) {
            case "AddTagsToResource" -> request.formParam("Tags.Tag.1.Key", "added")
                    .formParam("Tags.Tag.1.Value", "1").when().post("/");
            case "RemoveTagsFromResource" -> request.formParam("TagKeys.member.1", "team").when().post("/");
            default -> request.when().post("/");
        };
    }

    private UserCredentials blueOnly(String action) {
        String name = "tags-" + suffix();
        String authorization = auth(ACCOUNT, REGION, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""".formatted(action));
        return user;
    }

    /**
     * A Query call on the test's port: a cleanup runs after the test method, once Quarkus has reset RestAssured's port,
     * so every call names it.
     */
    private RequestSpecification query(String action, String authorization) {
        return given().port(endpoint.getPort()).formParam("Action", action).header("Authorization", authorization);
    }
}
