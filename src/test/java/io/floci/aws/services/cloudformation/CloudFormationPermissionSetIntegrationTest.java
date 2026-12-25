package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Role;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The access a stack gives to an account with a permission set and an assignment, as far as its caller may do so
 * through IAM Identity Center: read from the role the account gets for it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationPermissionSetIntegrationTest extends CloudFormationEnforcementFixture {

    private static final AtomicLong TARGETS = new AtomicLong(868900000000L);
    private static final String INSTANCE = "arn:aws:sso:::instance/ssoins-7223b02a5d9f7c8e";
    private static final String GROUP = "11111111-2222-3333-4444-555555555555";
    private static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String VIEW_ONLY = "arn:aws:iam::aws:policy/job-function/ViewOnlyAccess";
    private static final String AUDIT = "arn:aws:iam::aws:policy/SecurityAudit";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
    private static final String BEFORE = "\"Description\":\"one\",\"SessionDuration\":\"PT2H\",\"ManagedPolicies\":[\""
            + READ_ONLY + "\"],\"InlinePolicy\":" + POLICY + ",\"Tags\":[{\"Key\":\"stage\",\"Value\":\"old\"},"
            + "{\"Key\":\"dropped\",\"Value\":\"x\"}]";
    private static final String AFTER = "\"Description\":\"two\",\"SessionDuration\":\"PT4H\",\"RelayStateType\":"
            + "\"https://example.com/\",\"ManagedPolicies\":[\"" + VIEW_ONLY + "\"],\"PermissionsBoundary\":{"
            + "\"CustomerManagedPolicyReference\":{\"Name\":\"boundary\",\"Path\":\"/team/\"}},"
            + "\"Tags\":[{\"Key\":\"stage\",\"Value\":\"new\"}]";
    private static final String SET_RIGHTS = allow("sso:CreatePermissionSet", "sso:UpdatePermissionSet",
            "sso:DeletePermissionSet", "sso:AttachManagedPolicyToPermissionSet",
            "sso:DetachManagedPolicyFromPermissionSet", "sso:PutInlinePolicyToPermissionSet",
            "sso:DeleteInlinePolicyFromPermissionSet", "sso:PutPermissionsBoundaryToPermissionSet",
            "sso:TagResource", "sso:UntagResource", "sso:ProvisionPermissionSet");

    private final String target = Long.toString(TARGETS.incrementAndGet());
    private final String name = "cfn-" + suffix;
    private IamClient targetIam;

    CloudFormationPermissionSetIntegrationTest() {
        super("000000000000");
    }

    @BeforeEach
    void openTargetAccount() {
        targetIam = AwsTestClients.create(IamClient.builder(), target, Region.US_EAST_1, baseUri);
        cleanup.register(targetIam::close);
    }

    @Test
    void theDocumentedPermissionsGiveChangeAndTakeTheAccess() {
        targetIam.createPolicy(policy -> policy.policyName("boundary").path("/team/").policyDocument(POLICY));
        Map<String, String> caller = caller(STACKS_ONLY, SET_RIGHTS,
                allow("sso:CreateAccountAssignment", "sso:DeleteAccountAssignment"));

        deploy("CreateStack", caller, template(BEFORE), "CREATE_COMPLETE");
        String permissionSet = permissionSet();
        assertEquals(permissionSet + "|" + INSTANCE, CfnRequests.physicalId(stack, "Set", root.get("Authorization")));
        assertEquals(String.join("|", INSTANCE, target, "AWS_ACCOUNT", permissionSet, "GROUP", GROUP),
                CfnRequests.physicalId(stack, "Assignment", root.get("Authorization")));
        assertEarlierAccess();
        String roleId = role().roleId();

        deploy("UpdateStack", caller, template(AFTER), "UPDATE_COMPLETE");
        Role role = role();
        assertEquals(roleId, role.roleId());
        assertEquals(Set.of(VIEW_ONLY), attached(role));
        assertEquals(List.of(), inline(role));
        assertThat(role.permissionsBoundary().permissionsBoundaryArn(), containsString(":policy/team/boundary"));
        assertEquals(14400, role.maxSessionDuration());
        describe(permissionSet).body("PermissionSet.Description", equalTo("two"))
                .body("PermissionSet.RelayState", equalTo("https://example.com/"));
        assertEquals(Map.of("stage", "new"), tags(permissionSet));

        deleteStack(caller);
        assertEquals(List.of(), roles());
        sso("DescribePermissionSet", request(permissionSet)).statusCode(400);
    }

    @Test
    void aCallerWithoutTheRightGivesNoAccess() {
        assertCreateRefused(caller(STACKS_ONLY, SET_RIGHTS), template(BEFORE), "sso:CreateAccountAssignment",
                "sso:CreateAccountAssignment");
        assertEquals(List.of(), roles());
    }

    @Test
    void aCallerWhoMayNotAttachAPolicyGetsNoPermissionSetWithIt() {
        assertCreateRefused(caller(STACKS_ONLY, allow("sso:CreatePermissionSet", "sso:TagResource",
                        "sso:PutInlinePolicyToPermissionSet", "sso:DeletePermissionSet")), template(BEFORE),
                "sso:AttachManagedPolicyToPermissionSet", "sso:AttachManagedPolicyToPermissionSet");
        // The name is free again, so nothing was left behind.
        sso("CreatePermissionSet", "{\"InstanceArn\":\"" + INSTANCE + "\",\"Name\":\"" + name + "\"}").statusCode(200);
        sso("DeletePermissionSet", request(permissionSet())).statusCode(200);
    }

    @Test
    void aFailedUpdatePutsTheAccessBack() {
        targetIam.createPolicy(policy -> policy.policyName("boundary").path("/team/").policyDocument(POLICY));
        deploy("CreateStack", root, template(BEFORE), "CREATE_COMPLETE");
        String roleId = role().roleId();

        String failing = template(AFTER)
                .replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Assignment") + "}}");
        deploy("UpdateStack", root, failing, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(roleId, role().roleId());
        assertEarlierAccess();
        describe(permissionSet()).body("PermissionSet.Description", equalTo("one"));
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(permissionSet()));
    }

    @Test
    void anUpdateRefusedAtTheTagsIsUndoneWithoutTheRightToTag() {
        deploy("CreateStack", root, template(BEFORE), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("sso:UpdatePermissionSet", "sso:ProvisionPermissionSet")),
                template(BEFORE.replace("\"one\"", "\"two\"").replace("\"old\"", "\"new\"")),
                "UPDATE_ROLLBACK_COMPLETE");

        describe(permissionSet()).body("PermissionSet.Description", equalTo("one"));
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(permissionSet()));
    }

    @Test
    void theRightToTagTheInstanceDoesNotTagItsPermissionSet() {
        deploy("CreateStack", root, template(BEFORE), "CREATE_COMPLETE");
        String tagged = template(BEFORE.replace("\"old\"", "\"new\""));
        String instance = statement("Allow", "sso:TagResource", INSTANCE);

        deploy("UpdateStack", caller(STACKS_ONLY, instance), tagged, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: sso:TagResource"));
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(permissionSet()));

        deploy("UpdateStack", caller(STACKS_ONLY, instance, statement("Allow", "sso:TagResource", permissionSet())),
                tagged, "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new", "dropped", "x"), tags(permissionSet()));
    }

    /** The permission set's own template stays the same; a failed update in between leaves it at the earlier value. */
    @Test
    void aPolicyNarrowedAtItsSourceIsNarrowedInTheAccount() {
        String properties = "\"InlinePolicy\":{\"Fn::GetAtt\":[\"Source\",\"Value\"]}";
        String wide = withSource(template(properties), POLICY);
        String narrow = withSource(template(properties), POLICY.replace("s3:GetObject", "s3:GetObjectTagging"));
        deploy("CreateStack", root, wide, "CREATE_COMPLETE");

        deploy("UpdateStack", root, narrow.replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Assignment")
                + "}}"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(inlinePolicy(role()), containsString("\"s3:GetObject\""));

        deploy("UpdateStack", root, narrow, "UPDATE_COMPLETE");
        assertThat(inlinePolicy(role()), containsString("\"s3:GetObjectTagging\""));
    }

    /** The boundary is not there in the account, so its role can't get it. */
    @Test
    void anUpdateThatCanNotBeProvisionedChangesNothing() {
        deploy("CreateStack", root, template(BEFORE), "CREATE_COMPLETE");

        deploy("UpdateStack", root, template(AFTER), "UPDATE_ROLLBACK_COMPLETE");

        assertEarlierAccess();
        describe(permissionSet()).body("PermissionSet.Description", equalTo("one"));
    }

    /** What someone attached and did not provision waits for them, not for a stack that fails. */
    @Test
    void aFailedUpdatePutsNoWaitingChangeInForce() {
        deploy("CreateStack", root, template(BEFORE), "CREATE_COMPLETE");
        sso("AttachManagedPolicyToPermissionSet", "{\"InstanceArn\":\"" + INSTANCE + "\",\"PermissionSetArn\":\""
                + permissionSet() + "\",\"ManagedPolicyArn\":\"" + AUDIT + "\"}").statusCode(200);

        deploy("UpdateStack", root, template(BEFORE.replace(READ_ONLY, "arn:aws:iam::222222222222:policy/own")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEarlierAccess();
        Set<String> attached = Set.copyOf(sso("ListManagedPoliciesInPermissionSet", request(permissionSet()))
                .statusCode(200).extract().<List<String>>path("AttachedManagedPolicies.Arn"));
        assertEquals(Set.of(READ_ONLY, AUDIT), attached);
    }

    @Test
    void anAssignmentThatIsThereIsNotTakenOver() {
        String permissionSet = sso("CreatePermissionSet", "{\"InstanceArn\":\"" + INSTANCE + "\",\"Name\":\"" + name
                + "\"}").statusCode(200).extract().path("PermissionSet.PermissionSetArn");
        cleanup.register(() -> sso("DeletePermissionSet", request(permissionSet)));
        sso("CreateAccountAssignment", "{" + assignment("\"" + permissionSet + "\"") + "}").statusCode(200);

        deploy("CreateStack", root, resource("AWS::SSO::Assignment", assignment("\"" + permissionSet + "\"")),
                "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("already exists"));
        assertEquals(1, roles().size());
    }

    private void assertEarlierAccess() {
        Role role = role();
        assertEquals(Set.of(READ_ONLY), attached(role));
        assertEquals(List.of("AwsSSOInlinePolicy"), inline(role));
        assertNull(role.permissionsBoundary());
        assertEquals(7200, role.maxSessionDuration());
    }

    private String template(String properties) {
        return "{\"Resources\":{\"Set\":{\"Type\":\"AWS::SSO::PermissionSet\",\"Properties\":{\"InstanceArn\":\""
                + INSTANCE + "\",\"Name\":\"" + name + "\"," + properties + "}},\"Assignment\":{\"Type\":"
                + "\"AWS::SSO::Assignment\",\"Properties\":{"
                + assignment("{\"Fn::GetAtt\":[\"Set\",\"PermissionSetArn\"]}") + "}}}}";
    }

    private String inlinePolicy(Role role) {
        return URLDecoder.decode(targetIam.getRolePolicy(request -> request.roleName(role.roleName())
                .policyName("AwsSSOInlinePolicy")).policyDocument(), StandardCharsets.UTF_8);
    }

    private String assignment(String permissionSet) {
        return "\"InstanceArn\":\"" + INSTANCE + "\",\"PermissionSetArn\":" + permissionSet + ",\"TargetId\":\""
                + target + "\",\"TargetType\":\"AWS_ACCOUNT\",\"PrincipalType\":\"GROUP\",\"PrincipalId\":\"" + GROUP + "\"";
    }

    private static String request(String permissionSet) {
        return "{\"InstanceArn\":\"" + INSTANCE + "\",\"PermissionSetArn\":\"" + permissionSet + "\"}";
    }

    /** The ARN of the permission set with the test's name. */
    private String permissionSet() {
        List<String> arns = sso("ListPermissionSets", "{\"InstanceArn\":\"" + INSTANCE + "\",\"MaxResults\":100}")
                .statusCode(200).extract().path("PermissionSets");
        return arns.stream().filter(arn -> name.equals(describe(arn).extract().path("PermissionSet.Name")))
                .findFirst().orElseThrow();
    }

    private ValidatableResponse describe(String permissionSet) {
        return sso("DescribePermissionSet", request(permissionSet)).statusCode(200);
    }

    private Map<String, String> tags(String permissionSet) {
        List<Map<String, String>> tags = sso("ListTagsForResource", "{\"InstanceArn\":\"" + INSTANCE
                + "\",\"ResourceArn\":\"" + permissionSet + "\"}").statusCode(200).extract().path("Tags");
        return tags.stream().filter(tag -> !tag.get("Key").startsWith("aws:"))
                .collect(Collectors.toMap(tag -> tag.get("Key"), tag -> tag.get("Value")));
    }

    private ValidatableResponse sso(String operation, String body) {
        return given().port(port()).header("Authorization", auth(account, "sso"))
                .header("X-Amz-Target", "SWBExternalService." + operation)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }

    private Role role() {
        List<Role> roles = roles();
        assertEquals(1, roles.size());
        return targetIam.getRole(role -> role.roleName(roles.getFirst().roleName())).role();
    }

    private List<Role> roles() {
        return targetIam.listRoles(request -> request.pathPrefix("/aws-reserved/")).roles();
    }

    private Set<String> attached(Role role) {
        return targetIam.listAttachedRolePolicies(request -> request.roleName(role.roleName())).attachedPolicies()
                .stream().map(AttachedPolicy::policyArn).collect(Collectors.toSet());
    }

    private List<String> inline(Role role) {
        return targetIam.listRolePolicies(request -> request.roleName(role.roleName())).policyNames();
    }
}
