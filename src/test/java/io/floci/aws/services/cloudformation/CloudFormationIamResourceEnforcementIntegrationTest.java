package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, a stack makes, changes and deletes its {@code AWS::IAM::*} resources only as far as its
 * service role, or without one the caller of the operation, may do the same through IAM.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIamResourceEnforcementIntegrationTest extends CloudFormationEnforcementFixture {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String JSON_1_0 = "application/x-amz-json-1.0";
    private static final String HANDLE = "\"%s\":{\"Type\":\"AWS::CloudFormation::WaitConditionHandle\"}";

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final String roleName = "app-" + suffix;

    @AfterEach
    void removeTheOrganization() {
        organizations.cleanup();
    }

    /** The hole: whoever could call CreateStack alone could make a role with any policy. */
    @Test
    void aCallerWithNoRightsInIamCannotMakeARoleThroughAStack() {
        Map<String, String> caller = caller(STACKS_ONLY);

        assertCreateRefused(caller, role(""), "iam:CreateRole", ":user/");

        assertNoRole();
    }

    @Test
    void theRightIsDecidedOnTheRolesArn() {
        String others = role("").replace(roleName, "other-" + suffix);
        Map<String, String> caller = caller(STACKS_ONLY,
                statement("Allow", "iam:*", "arn:aws:iam::" + account + ":role/app-*"));

        assertCreateRefused(caller, others, "iam:CreateRole", "role/other-" + suffix);
        iam("GetRole", "RoleName", "other-" + suffix).statusCode(404);
        deleteStack(root);
        deploy("CreateStack", caller, role(""), "CREATE_COMPLETE");
    }

    /** The role is made before its policy is refused, and does not stay without it. */
    @Test
    void aRoleWhoseInlinePolicyIsRefusedIsRemovedAgain() {
        Map<String, String> caller = caller(STACKS_ONLY, statement("Allow", "iam:CreateRole", "*"),
                statement("Allow", "iam:DeleteRole", "*"));

        assertCreateRefused(caller, role(inline("iam:*")), "iam:PutRolePolicy", ":user/");

        assertNoRole();
    }

    @Test
    void theStacksServiceRoleIsDecidedForAndNotItsCaller() {
        String unable = serviceRole("unable", STACKS_ONLY);
        String able = serviceRole("able", statement("Allow", "iam:*", "*"));

        createAs(root, role(""), unable);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("assumed-role/unable-" + suffix + "/AWSCloudFormation"));
        assertNoRole();
        deleteStack(root);

        Map<String, String> caller = caller(STACKS_ONLY, statement("Allow", "iam:PassRole", able));
        createAs(caller, role(""), able);
        assertEquals("CREATE_COMPLETE", terminal());
        deleteStack(caller);
        assertNoRole();
    }

    @Test
    void aSessionPolicyBoundsWhatTheCallersStackMayDo() {
        EnforcementFixtures.createRole(cleanup, port(), account, "/", "deployer-" + suffix,
                policyOf(statement("Allow", "*", "*")));
        String arn = "arn:aws:iam::" + account + ":role/deployer-" + suffix;

        assertCreateRefused(session(arn, policyOf(STACKS_ONLY)), role(""), "iam:CreateRole", "assumed-role/deployer-");
        deleteStack(root);
        deploy("CreateStack", session(arn, policyOf(STACKS_ONLY + "," + statement("Allow", "iam:*", "*"))), role(""),
                "CREATE_COMPLETE");
    }

    @Test
    void aPermissionsBoundaryBoundsWhatTheCallersStackMayDo() {
        String boundary = managedPolicy("boundary", STACKS_ONLY);
        String user = "bounded-" + suffix;
        Map<String, String> caller = user(user, statement("Allow", "*", "*"));
        iam("PutUserPermissionsBoundary", "UserName", user, "PermissionsBoundary", boundary).statusCode(200);

        assertCreateRefused(caller, role(""), "iam:CreateRole", user);

        assertNoRole();
    }

    /** A policy that lets no role be made without a boundary holds for one a template makes. */
    @Test
    void aConditionOnTheNewRolesBoundaryHolds() {
        String boundary = managedPolicy("cap", STACKS_ONLY);
        Map<String, String> caller = caller(STACKS_ONLY, "{\"Effect\":\"Allow\",\"Action\":\"iam:CreateRole\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"iam:PermissionsBoundary\":\"" + boundary
                + "\"}}}");

        assertCreateRefused(caller, role(""), "iam:CreateRole", ":user/");
        deleteStack(root);
        deploy("CreateStack", caller, role(",\"PermissionsBoundary\":\"" + boundary + "\""), "CREATE_COMPLETE");
    }

    /** The caller's own rights carry the keys of a call CloudFormation forwards; the service role's do not. */
    @Test
    void aRightForCallsThroughCloudFormationIsTheCallersAlone() {
        String through = "{\"Effect\":\"Allow\",\"Action\":\"iam:*\",\"Resource\":\"*\",\"Condition\":"
                + "{\"ForAnyValue:StringEquals\":{\"aws:CalledVia\":\"cloudformation.amazonaws.com\"}}}";
        Map<String, String> caller = caller(STACKS_ONLY, through);
        EnforcementFixtures.query(port(), caller.get("Authorization").replace("/cloudformation/", "/iam/"),
                "CreateRole", "RoleName", roleName, "AssumeRolePolicyDocument", TRUST_EC2).statusCode(403);

        deploy("CreateStack", caller, role(""), "CREATE_COMPLETE");
        deleteStack(caller);

        createAs(root, role(""), serviceRole("through", through));
        assertEquals("ROLLBACK_COMPLETE", terminal());
    }

    @Test
    void anInstanceProfileNeedsPassRoleOnItsRole() {
        String template = "{\"Resources\":{\"Profile\":{\"Type\":\"AWS::IAM::InstanceProfile\",\"Properties\":{"
                + "\"InstanceProfileName\":\"" + roleName + "\",\"Roles\":[\"host-" + suffix + "\"]}}}}";
        String host = EnforcementFixtures.createRole(cleanup, port(), account, "/", "host-" + suffix, TRUST_EC2, NOTHING);
        String profiles = "{\"Effect\":\"Allow\",\"Action\":[\"iam:CreateInstanceProfile\","
                + "\"iam:AddRoleToInstanceProfile\",\"iam:RemoveRoleFromInstanceProfile\","
                + "\"iam:DeleteInstanceProfile\"],\"Resource\":\"*\"}";

        assertCreateRefused(caller(STACKS_ONLY, profiles), template, "iam:PassRole", host);
        iam("GetInstanceProfile", "InstanceProfileName", roleName).statusCode(404);
        deleteStack(root);
        Map<String, String> passing = caller(STACKS_ONLY, profiles, "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\","
                + "\"Resource\":\"" + host + "\",\"Condition\":{\"StringEquals\":"
                + "{\"iam:PassedToService\":\"ec2.amazonaws.com\"}}}");
        deploy("CreateStack", passing, template, "CREATE_COMPLETE");
        deleteStack(passing);
    }

    /** A policy on what may be attached holds for a role a template makes. */
    @Test
    void aConditionOnTheAttachedPolicyHolds() {
        Map<String, String> caller = caller(STACKS_ONLY, statement("Allow", "iam:*", "*"), "{\"Effect\":\"Deny\","
                + "\"Action\":\"iam:AttachRolePolicy\",\"Resource\":\"*\",\"Condition\":{\"ArnEquals\":"
                + "{\"iam:PolicyARN\":\"arn:aws:iam::aws:policy/AdministratorAccess\"}}}");
        String attached = ",\"ManagedPolicyArns\":[\"arn:aws:iam::aws:policy/%s\"]";

        assertCreateRefused(caller, role(attached.formatted("AdministratorAccess")), "iam:AttachRolePolicy",
                "explicit deny");
        assertNoRole();
        deleteStack(root);
        deploy("CreateStack", caller, role(attached.formatted("ReadOnlyAccess")), "CREATE_COMPLETE");
    }

    /** A profile whose new role may not be passed keeps the one it has, though its caller may take that one away. */
    @Test
    void aRefusedRoleLeavesTheInstanceProfileTheRoleItHad() {
        String template = resource("AWS::IAM::InstanceProfile", "\"InstanceProfileName\":\"" + roleName
                + "\",\"Roles\":[\"%s-" + suffix + "\"]");
        for (String host : List.of("first", "second")) {
            EnforcementFixtures.createRole(cleanup, port(), account, "/", host + "-" + suffix, TRUST_EC2, NOTHING);
        }
        deploy("CreateStack", root, template.formatted("first"), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "iam:*InstanceProfile", "*")),
                template.formatted("second"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString("iam:PassRole"));
        assertEquals("first-" + suffix, iam("GetInstanceProfile", "InstanceProfileName", roleName).statusCode(200)
                .extract().xmlPath().getString("**.find { it.name() == 'RoleName' }"));
    }

    /** A refused change of a policy leaves the one the role had. */
    @Test
    void aRefusedUpdateRollsBackToTheEarlierPolicy() {
        deploy("CreateStack", root, role(inline("sns:Publish")), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY), role(inline("iam:*")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("iam:PutRolePolicy"));
        assertThat(iam("GetRolePolicy", "RoleName", roleName, "PolicyName", "inline").statusCode(200)
                .extract().asString(), containsString("Publish"));
    }

    @Test
    void aRefusedDeleteFailsTheStackAndKeepsTheRole() {
        deploy("CreateStack", root, role(""), "CREATE_COMPLETE");

        cfn("DeleteStack", caller(STACKS_ONLY)).when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        iam("GetRole", "RoleName", roleName).statusCode(200);
    }

    /** An update asks for what it changes, so one of another resource needs no right in IAM. */
    @Test
    void anUpdateNeedsRightsForWhatItChangesAlone() {
        deploy("CreateStack", root, everyType("first", ""), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY), everyType("first", "," + HANDLE.formatted("Second")),
                "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "iam:TagRole", "*")),
                everyType("first", "," + HANDLE.formatted("Second")).replace("\"Value\":\"a\"", "\"Value\":\"b\""),
                "UPDATE_COMPLETE");

        assertThat(iam("ListRoleTags", "RoleName", roleName).statusCode(200).extract().asString(),
                containsString("<Value>b</Value>"));
    }

    /**
     * A rollback publishes the previous document as a version of its own, for which the oldest of five makes room: what
     * the update was allowed is enough, and no right to set the default version is asked for.
     */
    @Test
    void aFailedUpdateOfAManagedPolicyAtTheVersionLimitIsUndoneWithTheRightsOfAnUpdate() {
        deploy("CreateStack", root, managedPolicyResource("s3:Get1", "", ""), "CREATE_COMPLETE");
        for (int version = 2; version <= 5; version++) {
            deploy("UpdateStack", root, managedPolicyResource("s3:Get" + version, "", ""), "UPDATE_COMPLETE");
        }

        deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:CreatePolicyVersion", "iam:DeletePolicyVersion")),
                managedPolicyResource("s3:Put", "", CfnStackWaits.failingResourceAfter("Resource")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(iam("GetPolicy", "PolicyArn", managedPolicyArn()).statusCode(200).extract().asString(),
                containsString("<DefaultVersionId>v7</DefaultVersionId>"));
        assertThat(iam("GetPolicyVersion", "PolicyArn", managedPolicyArn(), "VersionId", "v7").statusCode(200)
                .extract().asString(), containsString("Get5"));
    }

    /** A rollback without the rights it needs is reported as failed, and one with them finishes it. */
    @Test
    void aRollbackThatMayNotPutAManagedPolicyBackFailsUntilItIsContinuedWithTheRights() {
        String before = EnforcementFixtures.createRole(cleanup, port(), account, "/", "before-" + suffix, TRUST_EC2, NOTHING);
        String after = EnforcementFixtures.createRole(cleanup, port(), account, "/", "after-" + suffix, TRUST_EC2, NOTHING);
        deploy("CreateStack", root, managedPolicyResource("s3:Get1", "before-" + suffix, ""), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "iam:AttachRolePolicy", after),
                        statement("Allow", "iam:DetachRolePolicy", before)),
                managedPolicyResource("s3:Get1", "after-" + suffix, CfnStackWaits.failingResourceAfter("Resource")),
                "UPDATE_ROLLBACK_FAILED");

        assertEquals(List.of("after-" + suffix), managedPolicyRoles());
        cfn("ContinueUpdateRollback", root).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
        assertEquals(List.of("before-" + suffix), managedPolicyRoles());
    }

    private String managedPolicyResource(String action, String role, String more) {
        return "{\"Resources\":{\"Resource\":{\"Type\":\"AWS::IAM::ManagedPolicy\",\"Properties\":{"
                + "\"ManagedPolicyName\":\"" + roleName + "\",\"PolicyDocument\":"
                + policyOf(statement("Allow", action, "*"))
                + (role.isEmpty() ? "" : ",\"Roles\":[\"" + role + "\"]") + "}}" + more + "}}";
    }

    private String managedPolicyArn() {
        return "arn:aws:iam::" + account + ":policy/" + roleName;
    }

    private List<String> managedPolicyRoles() {
        return iam("ListEntitiesForPolicy", "PolicyArn", managedPolicyArn()).statusCode(200).extract().xmlPath()
                .getList("**.findAll { it.name() == 'RoleName' }", String.class);
    }

    /** The permissions docs/services/cloudformation.md lists for the types are enough to make, change and delete them. */
    @Test
    void theDocumentedPermissionsAreEnoughForEveryType() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("iam:CreateRole", "iam:UpdateRole", "iam:DeleteRole",
                "iam:UpdateAssumeRolePolicy", "iam:TagRole", "iam:UntagRole", "iam:AttachRolePolicy",
                "iam:DetachRolePolicy", "iam:PutRolePolicy", "iam:DeleteRolePolicy", "iam:PutUserPolicy",
                "iam:DeleteUserPolicy", "iam:CreatePolicy", "iam:CreatePolicyVersion", "iam:DeletePolicyVersion",
                "iam:DeletePolicy", "iam:CreateInstanceProfile", "iam:AddRoleToInstanceProfile", "iam:PassRole",
                "iam:RemoveRoleFromInstanceProfile", "iam:DeleteInstanceProfile", "iam:CreateUser", "iam:UpdateUser",
                "iam:DeleteUser", "iam:TagUser", "iam:UntagUser", "iam:CreateAccessKey", "iam:UpdateAccessKey",
                "iam:DeleteAccessKey", "iam:CreateServiceLinkedRole", "iam:DeleteServiceLinkedRole"));

        deploy("CreateStack", caller, everyType("first", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, everyType("second", ""), "UPDATE_COMPLETE");
        deleteStack(caller);

        assertNoRole();
        iam("GetUser", "UserName", "user-" + suffix).statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "ManagedPolicy", "Profile", "User", "Linked"})
    void eachTypeIsRefusedToACallerWithoutRights(String logicalId) {
        String template = switch (logicalId) {
            case "Role" -> role("");
            case "ManagedPolicy" -> resource("AWS::IAM::ManagedPolicy", "\"PolicyDocument\":" + NOTHING);
            case "Profile" -> resource("AWS::IAM::InstanceProfile", "\"Roles\":[\"none\"]");
            case "User" -> resource("AWS::IAM::User", "\"Path\":\"/\"");
            default -> resource("AWS::IAM::ServiceLinkedRole", "\"AWSServiceName\":\"autoscaling.amazonaws.com\"");
        };

        assertCreateRefused(caller(STACKS_ONLY), template, "iam:Create", ":user/");
    }

    @Test
    void aDenyOnTheServiceLinkedRoleHolds() {
        String role = ":role/aws-service-role/autoscaling.amazonaws.com/AWSServiceRoleForAutoScaling";

        assertCreateRefused(caller(STACKS_ONLY, allow("iam:*"), statement("Deny", "iam:CreateServiceLinkedRole",
                "arn:aws:iam::" + account + role)), resource("AWS::IAM::ServiceLinkedRole",
                "\"AWSServiceName\":\"autoscaling.amazonaws.com\""), "iam:CreateServiceLinkedRole", role);
    }

    /** What is attached to or made for a principal the stack does not own is refused as well. */
    @Test
    void aPolicyAndAKeyForAnExistingPrincipalAreRefused() {
        String victim = "victim-" + suffix;
        user(victim, STACKS_ONLY);

        for (Map.Entry<String, String> each : Map.of(
                "iam:PutUserPolicy", resource("AWS::IAM::Policy", "\"PolicyName\":\"more\",\"Users\":[\"" + victim
                        + "\"],\"PolicyDocument\":" + policyOf(statement("Allow", "*", "*"))),
                "iam:CreateAccessKey", resource("AWS::IAM::AccessKey", "\"UserName\":\"" + victim + "\"")).entrySet()) {
            assertCreateRefused(caller(STACKS_ONLY), each.getValue(), each.getKey(), "user/" + victim);
            deleteStack(root);
        }
        iam("GetUserPolicy", "UserName", victim, "PolicyName", "more").statusCode(404);
    }

    /**
     * An instance of a stack set with service-managed permissions acts as the administrator StackSets makes in its
     * account, also where an account moved into a target sets the deployment off and no one signs a request.
     */
    @Test
    void aServiceManagedStackSetMakesItsRolesInEachAccount() {
        String organizationRoot = organizations.createWithTrustedAccess(account);
        String target = organizations.createOu(account, organizationRoot, "Target");
        String first = organizations.createAccount(account, "first-" + suffix + "@example.com", "First", target,
                organizationRoot);
        stackSet("CreateStackSet").formParam("TemplateBody", role(inline("sns:Publish")))
                .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM").formParam("PermissionModel", "SERVICE_MANAGED")
                .formParam("AutoDeployment.Enabled", "true")
                .formParam("AutoDeployment.RetainStacksOnAccountRemoval", "false")
                .when().post("/").then().statusCode(200);
        stackSet("CreateStackInstances").formParam("DeploymentTargets.OrganizationalUnitIds.member.1", target)
                .formParam("Regions.member.1", "us-east-1").when().post("/").then().statusCode(200);
        awaitRole(first, 200);

        String second = organizations.createAccount(account, "second-" + suffix + "@example.com", "Second", target,
                organizationRoot);
        awaitRole(second, 200);
        organizations.moveAccount(account, second, target, organizationRoot);
        awaitRole(second, 404);

        stackSet("DeleteStackInstances").formParam("DeploymentTargets.OrganizationalUnitIds.member.1", target)
                .formParam("Regions.member.1", "us-east-1").formParam("RetainStacks", "false")
                .when().post("/").then().statusCode(200);
        awaitRole(first, 404);
    }

    /** The tags a request has replace those of the stack set, so one that it leaves out is taken away. */
    @Test
    void anUpdateOfAStackSetLeavesATagOutOnlyForWhoMayTakeItAway() {
        String pass = allow("iam:PassRole");
        Map<String, String> tagger = caller(STACKS_ONLY, pass, statement("Deny", "cloudformation:UntagResource", "*"));
        Map<String, String> keeper = caller(STACKS_ONLY, pass, """
                {"Effect": "Deny", "Action": "cloudformation:UntagResource", "Resource": "*",
                 "Condition": {"ForAnyValue:StringEquals": {"aws:TagKeys": "owner"}}}""");
        tagged("CreateStackSet", root, "team", "owner").statusCode(200);

        tagged("UpdateStackSet", tagger, "team", "owner", "cost").statusCode(200);
        tagged("UpdateStackSet", tagger, "team", "owner").statusCode(403)
                .body(containsString("is not authorized to perform: cloudformation:UntagResource"));
        assertTags("team", "owner", "cost");

        tagged("UpdateStackSet", keeper, "team", "owner").statusCode(200);
        tagged("UpdateStackSet", keeper, "team").statusCode(403);
        tagged("UpdateStackSet", keeper).statusCode(200);
        assertTags("team", "owner");

        request("UpdateStackSet", tagger).formParam("Tags", "").when().post("/").then().statusCode(403);
        assertTags("team", "owner");
        request("UpdateStackSet", caller(STACKS_ONLY, pass)).formParam("Tags", "").when().post("/").then()
                .statusCode(200);
        assertTags();
    }

    private ValidatableResponse tagged(String action, Map<String, String> caller, String... keys) {
        RequestSpecification request = request(action, caller);
        for (int i = 0; i < keys.length; i++) {
            request.formParam("Tags.member." + (i + 1) + ".Key", keys[i])
                    .formParam("Tags.member." + (i + 1) + ".Value", "one");
        }
        return request.when().post("/").then();
    }

    private RequestSpecification request(String action, Map<String, String> caller) {
        return CfnRequests.cfn(action, null).headers(caller).formParam("StackSetName", stack).formParam("TemplateBody",
                "Resources: {Handle: {Type: 'AWS::CloudFormation::WaitConditionHandle'}}");
    }

    private void assertTags(String... keys) {
        String set = "DescribeStackSetResponse.DescribeStackSetResult.StackSet.Tags.member.Key";
        assertEquals(Set.of(keys), Set.copyOf(stackSet("DescribeStackSet").when().post("/").then().statusCode(200)
                .extract().xmlPath().getList(set)));
    }

    /** Cloud Control makes, updates and deletes a resource as its caller, or as the role the request names. */
    @Test
    void cloudControlIsHeldToTheSameRights() {
        Map<String, String> caller = caller(STACKS_ONLY);
        ObjectNode create = MAPPER.createObjectNode().put("TypeName", "AWS::IAM::Role").put("DesiredState",
                "{\"RoleName\":\"" + roleName + "\",\"AssumeRolePolicyDocument\":" + TRUST_EC2 + "}");
        ObjectNode delete = MAPPER.createObjectNode().put("TypeName", "AWS::IAM::Role").put("Identifier", roleName);

        JsonNode refused = created(caller, create);
        assertEquals("FAILED", refused.path("OperationStatus").asString());
        assertThat(refused.path("StatusMessage").asString(), containsString("iam:CreateRole"));
        assertNoRole();

        String able = serviceRole("control", statement("Allow", "iam:*", "*"));
        Map<String, String> passing = caller(STACKS_ONLY, statement("Allow", "iam:PassRole", able));
        assertEquals("SUCCESS", created(passing, create.deepCopy().put("RoleArn", able))
                .path("OperationStatus").asString());
        ObjectNode update = delete.deepCopy()
                .put("PatchDocument", "[{\"op\":\"add\",\"path\":\"/Description\",\"value\":\"changed\"}]");
        refused = ended(caller, "UpdateResource", update);
        assertEquals("FAILED", refused.path("OperationStatus").asString());
        assertThat(refused.path("StatusMessage").asString(), containsString("iam:"));
        iam("GetRole", "RoleName", roleName).statusCode(200).body(not(containsString("changed")));
        assertEquals("SUCCESS", ended(passing, "UpdateResource", update.deepCopy().put("RoleArn", able))
                .path("OperationStatus").asString());
        iam("GetRole", "RoleName", roleName).statusCode(200).body(containsString("changed"));
        cloudControl(caller, "DeleteResource", delete);
        iam("GetRole", "RoleName", roleName).statusCode(200);
        cloudControl(passing, "DeleteResource", delete.deepCopy().put("RoleArn", able)).then().statusCode(200);
        assertNoRole();
    }

    @Test
    void cloudControlPassesARoleOnlyForWhoMayPassIt() {
        ObjectNode create = MAPPER.createObjectNode().put("TypeName", "AWS::StepFunctions::StateMachine")
                .put("DesiredState", MAPPER.createObjectNode().put("RoleArn", serviceRole("machine", STACKS_ONLY))
                        .put("DefinitionString", "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Succeed\"}}}")
                        .toString());

        String machines = allow("states:CreateStateMachine");
        JsonNode refused = created(caller(STACKS_ONLY, machines), create);

        assertEquals("FAILED", refused.path("OperationStatus").asString());
        assertThat(refused.path("StatusMessage").asString(), containsString("PassRole"));
        assertEquals("SUCCESS", created(caller(STACKS_ONLY, machines, allow("iam:PassRole")), create)
                .path("OperationStatus").asString());
    }

    private RequestSpecification stackSet(String action) {
        return CfnRequests.cfn(action, null).headers(root).formParam("StackSetName", stack);
    }

    private void awaitRole(String inAccount, int statusCode) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> EnforcementFixtures.query(port(),
                auth(inAccount, "iam"), "GetRole", "RoleName", roleName).statusCode(statusCode));
    }

    private static Response cloudControl(Map<String, String> caller, String action, JsonNode request) {
        return given().headers(caller).header("X-Amz-Target", "CloudApiService." + action).contentType(JSON_1_0)
                .body(request.toString()).when().post("/");
    }

    private static JsonNode created(Map<String, String> caller, JsonNode request) {
        return ended(caller, "CreateResource", request);
    }

    private static JsonNode ended(Map<String, String> caller, String action, JsonNode request) {
        String answer = cloudControl(caller, action, request).then().statusCode(200).extract().asString();
        return CloudControlWaits.awaitCreateProgress(MAPPER.readTree(answer).path("ProgressEvent").path("RequestToken")
                .asString(), JSON_1_0, caller.get("Authorization"), Duration.ofSeconds(10));
    }

    private void assertNoRole() {
        iam("GetRole", "RoleName", roleName).statusCode(404);
    }

    private Map<String, String> session(String roleArn, String sessionPolicy) {
        XmlPath answer = EnforcementFixtures.query(port(), auth(account, "sts"), "AssumeRole", "RoleArn", roleArn,
                "RoleSessionName", "deploy", "Policy", sessionPolicy).statusCode(200).extract().xmlPath();
        String credentials = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", auth(answer.getString(credentials + "AccessKeyId"), "cloudformation"));
        headers.put("X-Amz-Security-Token", answer.getString(credentials + "SessionToken"));
        return headers;
    }

    private String managedPolicy(String name, String statements) {
        String arn = iam("CreatePolicy", "PolicyName", name + "-" + suffix, "PolicyDocument", policyOf(statements))
                .statusCode(200).extract().xmlPath().getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(port(), auth(account, "iam"), arn));
        return arn;
    }

    private String role(String more) {
        return resource("AWS::IAM::Role", "\"RoleName\":\"" + roleName + "\",\"AssumeRolePolicyDocument\":" + TRUST_EC2
                + more);
    }

    private static String inline(String action) {
        return ",\"Policies\":[{\"PolicyName\":\"inline\",\"PolicyDocument\":" + policyOf(statement("Allow", action, "*"))
                + "}]";
    }

    /** All seven types, each with something that differs from one {@code version} of the template to the next. */
    private String everyType(String version, String more) {
        String document = policyOf(statement("Allow", "sns:Publish", "arn:aws:sns:*:*:" + version));
        String trust = "first".equals(version) ? TRUST_EC2 : TRUST_EC2.replace("ec2.", "ecs-tasks.");
        return """
                {"Resources":{
                  "Role":{"Type":"AWS::IAM::Role","Properties":{"RoleName":"%1$s","AssumeRolePolicyDocument":%2$s,
                    "Description":"%3$s","Tags":[{"Key":"team","Value":"a"},{"Key":"%3$s","Value":"x"}],
                    "ManagedPolicyArns":["arn:aws:iam::aws:policy/%5$s"],
                    "Policies":[{"PolicyName":"%3$s","PolicyDocument":%4$s}]}},
                  "ManagedPolicy":{"Type":"AWS::IAM::ManagedPolicy","Properties":{"Roles":[{"Ref":"Role"}],
                    "PolicyDocument":%4$s}},
                  "Policy":{"Type":"AWS::IAM::Policy","Properties":{"PolicyName":"shared","PolicyDocument":%4$s,
                    "Roles":[{"Ref":"Role"}],"Users":[{"Ref":"User"}]}},
                  "Profile":{"Type":"AWS::IAM::InstanceProfile","Properties":{"Roles":[{"Ref":"Role"}]}},
                  "User":{"Type":"AWS::IAM::User","Properties":{"UserName":"user-%6$s","Path":"/%3$s/",
                    "Tags":[{"Key":"%3$s","Value":"x"}]}},
                  "Key":{"Type":"AWS::IAM::AccessKey","Properties":{"UserName":{"Ref":"User"},"Status":"%7$s"}},
                  "Linked":{"Type":"AWS::IAM::ServiceLinkedRole","Properties":{
                    "AWSServiceName":"autoscaling.amazonaws.com","CustomSuffix":"%6$s"}}%8$s}}"""
                .formatted(roleName, trust, version, document,
                        "first".equals(version) ? "ReadOnlyAccess" : "job-function/ViewOnlyAccess", suffix,
                        "first".equals(version) ? "Active" : "Inactive", more);
    }
}
