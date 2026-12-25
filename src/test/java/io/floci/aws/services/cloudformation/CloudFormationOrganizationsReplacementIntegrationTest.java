package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * No Organizations call moves an organizational unit or changes the type of a policy, so a stack update that does makes
 * a new one and deletes the old one, once the update is through and only when nothing outside the template uses it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationOrganizationsReplacementIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "organizations:CreateOrganizationalUnit";
    private static final String DELETE = "organizations:DeleteOrganizationalUnit";
    private static final String DETACH = "organizations:DetachPolicy";
    private static final String DELETE_POLICY = "organizations:DeletePolicy";
    private static final String SCP = "SERVICE_CONTROL_POLICY";
    private static final String RCP = "RESOURCE_CONTROL_POLICY";
    private static final String NOT_EMPTY = "still contains accounts or other OUs";

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private String organizationRoot;
    private String first;
    private String second;

    @BeforeEach
    void anOrganizationWithTwoUnits() {
        organizations("CreateOrganization", "FeatureSet", "ALL");
        organizationRoot = organizations.request(account, "ListRoots", "{}").post("/").then().statusCode(200)
                .extract().jsonPath().getString("Roots[0].Id");
        organizations("EnablePolicyType", "RootId", organizationRoot, "PolicyType", SCP);
        organizations("EnablePolicyType", "RootId", organizationRoot, "PolicyType", RCP);
        first = organizations.createOu(account, organizationRoot, "First");
        second = organizations.createOu(account, organizationRoot, "Second");
    }

    @AfterEach
    void removeTheStackAndTheOrganization() {
        deleteStack(root);
        organizations.cleanup();
    }

    @Test
    void whatTheTemplatePutsInTheUnitGoesToTheNewOne() {
        deploy("CreateStack", root, full(first, ""), "CREATE_COMPLETE");
        String unit = unitIn(first);
        String inner = unitIn(unit);
        String member = accountsIn(unit).getFirst();

        deploy("UpdateStack", root, full(second, ""), "UPDATE_COMPLETE");

        String replacement = unitIn(second);
        assertNotEquals(unit, replacement);
        assertEquals(List.of(member), accountsIn(replacement));
        assertNotEquals(inner, unitIn(replacement));
        assertEquals(List.of(replacement), policyTargets());
        assertEquals(List.of("kept"), organizations("ListTagsForResource", "ResourceId", replacement)
                .getList("Tags.findAll { !it.Key.startsWith('aws:') }.Key", String.class));
        assertEquals(List.of(), unitsIn(first));
    }

    @Test
    void aFailedUpdateKeepsTheUnitWithWhatIsInIt() {
        deploy("CreateStack", root, full(first, ""), "CREATE_COMPLETE");
        String unit = unitIn(first);
        String inner = unitIn(unit);
        List<String> members = accountsIn(unit);

        // No update renames an account, so this one fails after everything else is done.
        deploy("UpdateStack", root, full(second, "-renamed"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString("To modify the account name or account email attributes"));
        assertEquals(List.of(), unitsIn(second));
        assertEquals(List.of(unit), unitsIn(first));
        assertEquals(List.of(inner), unitsIn(unit));
        assertEquals(members, accountsIn(unit));
        assertEquals(List.of(unit), policyTargets());

        deploy("UpdateStack", root, full(second, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), unitsIn(first));
        assertEquals(members, accountsIn(unitIn(second)));
    }

    @Test
    void aUnitThatIsNotEmptyStaysWithTheAccountsInIt() {
        deploy("CreateStack", root, unit(first, ""), "CREATE_COMPLETE");
        String unit = unitIn(first);
        String outside = organizations.createAccount(account, "outside-" + suffix + "@example.com", "outside", unit,
                organizationRoot);

        deploy("UpdateStack", root, unit(second, ""), "UPDATE_COMPLETE");

        assertThat(stackEvents(), containsString(NOT_EMPTY));
        assertEquals(List.of(outside), accountsIn(unit));
        assertNotEquals(unit, unitIn(second));
        assertEquals(List.of(), accountsIn(unitIn(second)));
    }

    @Test
    void aRetainedUnitStays() {
        String retain = "\"UpdateReplacePolicy\":\"Retain\",";
        deploy("CreateStack", root, unit(first, retain), "CREATE_COMPLETE");
        String unit = unitIn(first);

        deploy("UpdateStack", root, unit(second, retain), "UPDATE_COMPLETE");

        assertEquals(List.of(unit), unitsIn(first));
        assertNotEquals(unit, unitIn(second));
    }

    @Test
    void theNewUnitIsMadeAndTheOldOneDeletedOnlyByWhoMayDoEach() {
        deploy("CreateStack", root, unit(first, ""), "CREATE_COMPLETE");
        String unit = unitIn(first);
        String unitArn = organizations("DescribeOrganizationalUnit", "OrganizationalUnitId", unit)
                .getString("OrganizationalUnit.Arn");

        Map<String, String> mayNotCreate = caller(STACKS_ONLY, allow("organizations:*"),
                statement("Deny", CREATE, "*"));
        deploy("UpdateStack", mayNotCreate, unit(second, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + CREATE));
        assertEquals(List.of(unit), unitsIn(first));
        assertEquals(List.of(), unitsIn(second));

        Map<String, String> mayNotDelete = caller(STACKS_ONLY, allow("organizations:*"),
                statement("Deny", DELETE, unitArn));
        deploy("UpdateStack", mayNotDelete, unit(second, ""), "UPDATE_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + DELETE + " on resource: "
                + unitArn));
        assertEquals(List.of(unit), unitsIn(first));

        Map<String, String> mayDoBoth = caller(STACKS_ONLY, allow(CREATE, "organizations:TagResource", DELETE));
        deploy("UpdateStack", mayDoBoth, unit(organizationRoot, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), unitsIn(second));
    }

    /** The unit it is attached to is replaced in the same update, so what each policy is on differs, too. */
    @Test
    void aPolicyOfAnotherTypeIsPutOnTheTargetsOfTheTemplate() {
        deploy("CreateStack", root, unitAndPolicy(first, SCP, ""), "CREATE_COMPLETE");
        String unit = unitIn(first);
        assertEquals(Set.of(unit, first), Set.copyOf(targetsOf(policy(SCP))));

        deploy("UpdateStack", root, unitAndPolicy(second, RCP, ""), "UPDATE_COMPLETE");

        assertNull(policy(SCP));
        assertEquals(List.of(), unitsIn(first));
        assertEquals(Set.of(unitIn(second), first), Set.copyOf(targetsOf(policy(RCP))));
        assertThat(stackEvents(), not(containsString("DELETE_FAILED")));
    }

    @Test
    void aFailedUpdateKeepsThePolicyWithItsTargets() {
        deploy("CreateStack", root, unitAndPolicy(first, SCP, ""), "CREATE_COMPLETE");
        String policy = policy(SCP);
        List<String> targets = targetsOf(policy);

        deploy("UpdateStack", root, unitAndPolicy(second, RCP, "-renamed"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(stackEvents(), containsString("To modify the account name or account email attributes"));
        assertEquals(policy, policy(SCP));
        assertEquals(targets, targetsOf(policy));
        assertNull(policy(RCP));
    }

    @Test
    void aPolicyThatIsAttachedOutsideTheTemplateStaysThere() {
        deploy("CreateStack", root, policyOn(first, SCP, ""), "CREATE_COMPLETE");
        String policy = policy(SCP);
        organizations("AttachPolicy", "PolicyId", policy, "TargetId", second);

        deploy("UpdateStack", root, policyOn(first, RCP, ""), "UPDATE_COMPLETE");

        assertThat(stackEvents(), containsString("The policy " + policy + " is still attached to 1 target(s)."));
        assertEquals(List.of(second), targetsOf(policy));
        assertEquals(List.of(first), targetsOf(policy(RCP)));

        deleteStack(root);
        assertNull(policy(RCP));
        assertEquals(List.of(second), targetsOf(policy));
    }

    @Test
    void aRetainedPolicyStaysOnItsTargets() {
        String retain = "\"UpdateReplacePolicy\":\"Retain\",";
        deploy("CreateStack", root, policyOn(first, SCP, retain), "CREATE_COMPLETE");

        Map<String, String> mayNotDetach = caller(STACKS_ONLY, allow("organizations:*"),
                statement("Deny", DETACH, "*"));
        deploy("UpdateStack", mayNotDetach, policyOn(first, RCP, retain), "UPDATE_COMPLETE");

        assertEquals(List.of(first), targetsOf(policy(SCP)));
        assertEquals(List.of(first), targetsOf(policy(RCP)));
    }

    /** Taking the old policy off its targets lifts what it denies there, so it is asked for on each. */
    @Test
    void thePolicyIsReplacedOnlyByWhoMayTakeItOffItsTargetsAndDeleteIt() {
        deploy("CreateStack", root, policyOn(first, SCP, ""), "CREATE_COMPLETE");
        String policy = policy(SCP);
        String policyArn = organizations("DescribePolicy", "PolicyId", policy)
                .getString("Policy.PolicySummary.Arn");

        Map<String, String> mayNotDetach = caller(STACKS_ONLY, allow("organizations:*"),
                statement("Deny", DETACH, policyArn));
        deploy("UpdateStack", mayNotDetach, policyOn(first, RCP, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + DETACH + " on resource: "
                + policyArn));
        assertEquals(List.of(first), targetsOf(policy));
        assertNull(policy(RCP));

        Map<String, String> mayDoAll = caller(STACKS_ONLY, allow("organizations:CreatePolicy",
                "organizations:AttachPolicy", DETACH, DELETE_POLICY));
        deploy("UpdateStack", mayDoAll, policyOn(first, RCP, ""), "UPDATE_COMPLETE");
        assertNull(policy(SCP));
        assertEquals(List.of(first), targetsOf(policy(RCP)));

        Map<String, String> mayNotDelete = caller(STACKS_ONLY, allow("organizations:*"),
                statement("Deny", DELETE_POLICY, "*"));
        String kept = policy(RCP);
        deploy("UpdateStack", mayNotDelete, policyOn(first, SCP, ""), "UPDATE_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + DELETE_POLICY));
        assertEquals(List.of(first), targetsOf(kept));
    }

    private String policyOn(String target, String type, String policies) {
        return "{\"Resources\":{" + policyResource("\"" + target + "\"", type, policies) + "}}";
    }

    private String policyResource(String targets, String type, String policies) {
        return """
                "Policy": {"Type": "AWS::Organizations::Policy", %s "Properties": {
                 "Name": "deny-%s", "Type": "%s", "TargetIds": [%s],
                 "Content": {"Version": "2012-10-17", "Statement": [
                     {"Effect": "Deny", "Principal": "*", "Action": "ec2:*", "Resource": "*"}]}}}
                """.formatted(policies, suffix, type, targets);
    }

    /** A unit, a policy on it and on the first unit, and an account that is made last. */
    private String unitAndPolicy(String parent, String type, String lastName) {
        return "{\"Resources\":{" + unitResource(parent, "") + ","
                + policyResource("{\"Ref\": \"Unit\"}, \"" + first + "\"", type, "") + """
                , "Last": {"Type": "AWS::Organizations::Account", "DeletionPolicy": "Delete",
                 "DependsOn": "Policy", "Properties": {"AccountName": "last%s", "Email": "last-%s@example.com"}}}}
                """.formatted(lastName, suffix);
    }

    /** The ID of the policy of the template that has {@code type}, or null when there is none. */
    private String policy(String type) {
        return organizations("ListPolicies", "Filter", type)
                .getString("Policies.find { it.Name == 'deny-" + suffix + "' }?.Id");
    }

    private List<String> targetsOf(String policy) {
        return organizations("ListTargetsForPolicy", "PolicyId", policy).getList("Targets.TargetId", String.class);
    }

    private String unit(String parent, String policies) {
        return "{\"Resources\":{" + unitResource(parent, policies) + "}}";
    }

    private static String unitResource(String parent, String policies) {
        return "\"Unit\":{\"Type\":\"AWS::Organizations::OrganizationalUnit\"," + policies + "\"Properties\":{"
                + "\"Name\":\"unit\",\"ParentId\":\"" + parent + "\",\"Tags\":[{\"Key\":\"kept\",\"Value\":\"v\"}]}}";
    }

    /** The unit with a unit, an account and a policy of the template in it, and an account that is made last. */
    private String full(String parent, String lastName) {
        return "{\"Resources\":{" + unitResource(parent, "") + """
                ,
                "Inner": {"Type": "AWS::Organizations::OrganizationalUnit", "Properties": {
                 "Name": "inner", "ParentId": {"Ref": "Unit"}}},
                "Member": {"Type": "AWS::Organizations::Account", "DeletionPolicy": "Delete", "Properties": {
                 "AccountName": "member", "Email": "member-%1$s@example.com", "ParentIds": [{"Ref": "Unit"}]}},
                "Policy": {"Type": "AWS::Organizations::Policy", "Properties": {
                 "Name": "deny-%1$s", "Type": "SERVICE_CONTROL_POLICY", "TargetIds": [{"Ref": "Unit"}],
                 "Content": {"Version": "2012-10-17", "Statement": [
                     {"Effect": "Deny", "Action": "ec2:*", "Resource": "*"}]}}},
                "Last": {"Type": "AWS::Organizations::Account", "DeletionPolicy": "Delete",
                 "DependsOn": ["Inner", "Member", "Policy"], "Properties": {
                 "AccountName": "last%2$s", "Email": "last-%1$s@example.com"}}}}
                """.formatted(suffix, lastName);
    }

    private String unitIn(String parent) {
        List<String> units = unitsIn(parent);
        assertEquals(1, units.size(), units::toString);
        return units.getFirst();
    }

    private List<String> unitsIn(String parent) {
        return organizations("ListOrganizationalUnitsForParent", "ParentId", parent)
                .getList("OrganizationalUnits.Id", String.class);
    }

    private List<String> accountsIn(String parent) {
        return organizations("ListAccountsForParent", "ParentId", parent).getList("Accounts.Id", String.class);
    }

    private List<String> policyTargets() {
        return targetsOf(policy(SCP));
    }

    /** One Organizations call of the management account, with string parameters. */
    private JsonPath organizations(String action, String... parameters) {
        StringBuilder body = new StringBuilder("{");
        for (int i = 0; i < parameters.length; i += 2) {
            body.append(i == 0 ? "" : ",").append('"').append(parameters[i]).append("\":\"")
                    .append(parameters[i + 1]).append('"');
        }
        return organizations.request(account, action, body.append('}').toString()).post("/").then().statusCode(200)
                .extract().jsonPath();
    }
}
