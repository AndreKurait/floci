package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack update that moves an {@code AWS::Organizations::Account} to another organizational unit
 * changes which service control policies bound the account, and one that fails puts it back.
 *
 * <p>One unit carries a policy that denies {@code organizations:DescribeOrganization}, which the member
 * account may otherwise call. The account is made in the other unit, moved into the denied one by an update
 * of its {@code ParentIds}, and moved to the root by an update that drops the property.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationOrganizationsAccountMoveScpIntegrationTest extends CloudFormationEnforcementFixture {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DENY_DESCRIBE = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"DenyDescribe\","
            + "\"Effect\":\"Deny\",\"Action\":\"organizations:DescribeOrganization\",\"Resource\":\"*\"}]}";

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String organizationRoot;
    private String allowedUnit;
    private String deniedUnit;

    @BeforeEach
    void anOrganizationWithAUnitThatDeniesDescribeOrganization() {
        organizations.request(account, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        organizationRoot = organizations.request(account, "ListRoots", "{}").post("/").then().statusCode(200)
                .extract().jsonPath().getString("Roots[0].Id");
        organizations.request(account, "EnablePolicyType",
                "{\"RootId\":\"" + organizationRoot + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}")
                .post("/").then().statusCode(200);
        String policy = organizations.request(account, "CreatePolicy", MAPPER.createObjectNode()
                .put("Name", "deny-describe-" + suffix).put("Type", "SERVICE_CONTROL_POLICY")
                .put("Description", "deny DescribeOrganization").put("Content", DENY_DESCRIBE).toString())
                .post("/").then().statusCode(200).extract().jsonPath().getString("Policy.PolicySummary.Id");
        allowedUnit = organizations.createOu(account, organizationRoot, "Allowed-" + suffix);
        deniedUnit = organizations.createOu(account, organizationRoot, "Denied-" + suffix);
        organizations.request(account, "AttachPolicy",
                "{\"PolicyId\":\"" + policy + "\",\"TargetId\":\"" + deniedUnit + "\"}")
                .post("/").then().statusCode(200);
    }

    @AfterEach
    void removeTheOrganization() {
        organizations.cleanup();
    }

    @Test
    void anAccountMovedByAnUpdateIsBoundByThePoliciesOfItsNewParentAndFreeOfThemAtTheRoot() {
        deploy("CreateStack", root, member(allowedUnit, "one"), "CREATE_COMPLETE");
        String member = organizations.request(account, "ListAccountsForParent",
                "{\"ParentId\":\"" + allowedUnit + "\"}").post("/").then().statusCode(200)
                .extract().jsonPath().getString("Accounts[0].Id");
        assertEquals(Map.of("team", "one"), tags("Resource", member));
        describeOrganizationAs(member).statusCode(200);

        deploy("UpdateStack", root, member(deniedUnit, "two"), "UPDATE_COMPLETE");

        assertEquals(deniedUnit, parentOf(member));
        assertEquals(Map.of("team", "two"), tags("Resource", member));
        describeOrganizationAs(member).statusCode(400).body(containsString("AccessDeniedException"));

        deploy("UpdateStack", root, member(null, null), "UPDATE_COMPLETE");

        assertEquals(organizationRoot, parentOf(member));
        assertEquals(Map.of(), tags("Resource", member));
        describeOrganizationAs(member).statusCode(200);
    }

    @Test
    void anUpdateThatFailsAfterTheMovePutsTheAccountBackInItsParentWithItsTags() {
        deploy("CreateStack", root, members(allowedUnit, "one", "Blocked"), "CREATE_COMPLETE");
        String member = organizations.request(account, "ListAccountsForParent",
                "{\"ParentId\":\"" + allowedUnit + "\"}").post("/").then().statusCode(200)
                .extract().jsonPath().getString("Accounts[0].Id");

        // The second account depends on the first and is renamed, which no update can do, so the update
        // fails once the first has been moved and retagged.
        deploy("UpdateStack", root, members(deniedUnit, "two", "Renamed"), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(allowedUnit, parentOf(member));
        assertEquals(Map.of("team", "one"), tags("Member", member));
        describeOrganizationAs(member).statusCode(200);
    }

    private ValidatableResponse describeOrganizationAs(String member) {
        return organizations.request(member, "DescribeOrganization", "{}").post("/").then();
    }

    private String parentOf(String member) {
        return organizations.request(account, "ListParents", "{\"ChildId\":\"" + member + "\"}")
                .post("/").then().statusCode(200).extract().jsonPath().getString("Parents[0].Id");
    }

    private Map<String, String> tags(String logicalId, String member) {
        List<Map<String, String>> tags = organizations.request(account, "ListTagsForResource",
                "{\"ResourceId\":\"" + member + "\"}").post("/").then().statusCode(200)
                .extract().jsonPath().getList("Tags");
        return StackTags.besideOwn(stack, logicalId, tags.stream()
                .collect(Collectors.toMap(tag -> tag.get("Key"), tag -> tag.get("Value"))));
    }

    /** The properties of the member account; a null parent or tag leaves the property out. */
    private String memberProperties(String parent, String team) {
        StringBuilder properties = new StringBuilder("\"AccountName\":\"member-" + suffix + "\",\"Email\":\"member-"
                + suffix + "@example.com\"");
        if (parent != null) {
            properties.append(",\"ParentIds\":[\"").append(parent).append("\"]");
        }
        if (team != null) {
            properties.append(",\"Tags\":[{\"Key\":\"team\",\"Value\":\"").append(team).append("\"}]");
        }
        return properties.toString();
    }

    private String member(String parent, String team) {
        return resource("AWS::Organizations::Account", memberProperties(parent, team));
    }

    /** The member account, and one that depends on it and carries the name {@code blockedName}. */
    private String members(String parent, String team, String blockedName) {
        return "{\"Resources\":{\"Member\":{\"Type\":\"AWS::Organizations::Account\",\"Properties\":{"
                + memberProperties(parent, team) + "}},\"Blocked\":{\"Type\":\"AWS::Organizations::Account\","
                + "\"DependsOn\":\"Member\",\"Properties\":{\"AccountName\":\"" + blockedName + "-" + suffix
                + "\",\"Email\":\"blocked-" + suffix + "@example.com\"}}}}";
    }
}
