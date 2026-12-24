package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static io.floci.aws.services.cloudformation.IdentityStoreStacks.call;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.group;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.member;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.membership;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.only;
import static io.floci.aws.services.cloudformation.IdentityStoreStacks.user;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::IdentityStore::User}, {@code Group} and {@code GroupMembership}. */
@QuarkusTest
class CloudFormationIdentityStoreIntegrationTest {

    private static final String STORE = "d-0a1b2c3d4e";
    /** The store of the default account's IAM Identity Center instance. */
    private static final String HELD_STORE = "d-9067f2a3c1";
    private static final String AUTH = EnforcementFixtures.auth("000000000000", "identitystore");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-identity");

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void usersAndGroupsChangeInPlaceAndAMembershipMovesToAnotherGroup() {
        Stack created = stack.create(template(", \"Title\": \"One\", \"Name\": {\"GivenName\": \"Ann\", "
                + "\"FamilyName\": \"One\"}", ", \"Description\": \"one\"", "One", ""));
        String userId = output(created, "UserId");
        String one = output(created, "OneId");
        assertThat(output(created, "User"), equalTo("arn:aws:identitystore:::user/" + userId));
        assertEquals("ENABLED", output(created, "UserStatus"));
        assertEquals(one + "|" + STORE, output(created, "One"));
        assertEquals(output(created, "MembershipId") + "|" + STORE, output(created, "Membership"));
        assertUser(userId, "One", "Ann", null);
        assertEquals("one", storedGroup(one).getString("Description"));
        assertTrue(member(AUTH, STORE, one, userId));

        String userTwo = ", \"Title\": \"Two\", \"Locale\": \"en-IE\"";
        stack.update(template(userTwo, ", \"Description\": \"two\"", "One",
                CfnStackWaits.failingResourceAfter("Membership")), "UPDATE_ROLLBACK_COMPLETE");
        assertUser(userId, "One", "Ann", null);
        assertEquals("one", storedGroup(one).getString("Description"));
        Stack updated = stack.update(template(userTwo, ", \"Description\": \"two\"", "Two", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "User"), output(updated, "User"));
        assertUser(userId, "Two", "Ann", "en-IE");
        assertEquals("two", storedGroup(one).getString("Description"));
        assertFalse(member(AUTH, STORE, one, userId));
        assertTrue(member(AUTH, STORE, output(updated, "TwoId"), userId));

        assertRefused(only(user(STORE, stack.name(), "")), "already exists");
        assertRefused(only(group(STORE, stack.name() + "-One", "")), "already exists");
        assertRefused(only(membership(STORE, '"' + output(updated, "TwoId") + '"', '"' + userId + '"')),
                "already exists");
        assertUser(userId, "Two", "Ann", "en-IE");

        CfnStackWaits.deleteStack(stack.name());
        call(AUTH, "DescribeUser", "{\"IdentityStoreId\": \"" + STORE + "\", \"UserId\": \"" + userId + "\"}")
                .then().statusCode(400).body("__type", containsString("ResourceNotFoundException"));
        call(AUTH, "DescribeGroup", "{\"IdentityStoreId\": \"" + STORE + "\", \"GroupId\": \"" + one + "\"}")
                .then().statusCode(400).body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void aStackChangesNoStoreOfAnotherAccount() {
        String name = stack.name() + "-other";
        String other = "940000000104";
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), other,
                Region.US_EAST_1)) {
            CfnStackWaits.createStack(stacks, name, only(user(HELD_STORE, name, "")), "ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(name, EnforcementFixtures.auth(other, "cloudformation")),
                    containsString("Identity store not found"));
            CfnStackWaits.deleteStack(stacks, name);
        }
        List<String> users = call(AUTH, "ListUsers", "{\"IdentityStoreId\": \"" + HELD_STORE + "\"}").then()
                .statusCode(200).extract().jsonPath().getList("Users.UserName");
        assertFalse(users.contains(name), users.toString());
        stack.create(only(user(HELD_STORE, name, "")));
    }

    private void assertRefused(String template, String reason) {
        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), second, template, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString(reason));
        CfnStackWaits.deleteStack(second);
    }

    private static void assertUser(String id, String title, String givenName, String locale) {
        JsonPath user = call(AUTH, "DescribeUser", "{\"IdentityStoreId\": \"" + STORE + "\", \"UserId\": \"" + id
                + "\"}").then().statusCode(200).extract().jsonPath();
        assertEquals(title, user.getString("Title"));
        assertEquals(givenName, user.getString("Name.GivenName"));
        if (locale == null) {
            assertNull(user.get("Locale"));
        } else {
            assertEquals(locale, user.getString("Locale"));
        }
    }

    private static JsonPath storedGroup(String id) {
        return call(AUTH, "DescribeGroup", "{\"IdentityStoreId\": \"" + STORE + "\", \"GroupId\": \"" + id + "\"}")
                .then().statusCode(200).extract().jsonPath();
    }

    private String template(String attributes, String description, String memberOf, String more) {
        return """
                {"Resources": {"User": %s, "One": %s, "Two": %s, "Membership": %s%s},
                 "Outputs": {"User": {"Value": {"Ref": "User"}}, "One": {"Value": {"Ref": "One"}},
                  "Membership": {"Value": {"Ref": "Membership"}},
                  "UserId": {"Value": {"Fn::GetAtt": ["User", "UserId"]}},
                  "UserStatus": {"Value": {"Fn::GetAtt": ["User", "UserStatus"]}},
                  "OneId": {"Value": {"Fn::GetAtt": ["One", "GroupId"]}},
                  "TwoId": {"Value": {"Fn::GetAtt": ["Two", "GroupId"]}},
                  "MembershipId": {"Value": {"Fn::GetAtt": ["Membership", "MembershipId"]}}}}"""
                .formatted(user(STORE, stack.name(), attributes), group(STORE, stack.name() + "-One", description),
                        group(STORE, stack.name() + "-Two", ""), membership(STORE,
                                "{\"Fn::GetAtt\": [\"" + memberOf + "\", \"GroupId\"]}",
                                "{\"Fn::GetAtt\": [\"User\", \"UserId\"]}"), more);
    }
}
