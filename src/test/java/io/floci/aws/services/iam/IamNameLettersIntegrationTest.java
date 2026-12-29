package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * IAM finds a user, group, role, instance profile, managed policy and embedded policy in whatever case a request
 * writes its name, and answers with the entity as it was created. AWS records it in its Emulator Evaluation Suite:
 * {@code check_iam_entity_names_case_insensitive_unique} for the Get of the five, {@code bap-user-reference-mistakes}
 * for {@code ListAttachedUserPolicies}, {@code execute-api-role-lookup-mistakes} for {@code GetRolePolicy}, which
 * gives the embedded policy's name back as it was asked for.
 */
@QuarkusTest
class IamNameLettersIntegrationTest {

    private static final String IAM = auth("test", "iam");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("Letters-");
    private final String swapped = name.toUpperCase();

    @Test
    void aUserAnswersToItsNameInOtherLetters() {
        cleanup.register(() -> EnforcementFixtures.removeUser(baseUri.getPort(), IAM, name));
        String id = iam("CreateUser", "UserName", name)
                .getString("CreateUserResponse.CreateUserResult.User.UserId");

        XmlPath user = iam("GetUser", "UserName", swapped).setRootPath("GetUserResponse.GetUserResult.User");
        assertEquals(name, user.getString("UserName"));
        assertEquals(id, user.getString("UserId"));

        iam("PutUserPolicy", "UserName", swapped, "PolicyName", "Reads", "PolicyDocument", IDENTITY_POLICY);
        XmlPath policy = iam("GetUserPolicy", "UserName", name, "PolicyName", "READS")
                .setRootPath("GetUserPolicyResponse.GetUserPolicyResult");
        assertEquals("READS", policy.getString("PolicyName"));
        assertEquals(name, policy.getString("UserName"));

        iam("ListAttachedUserPolicies", "UserName", swapped);
        iam("DeleteUserPolicy", "UserName", swapped, "PolicyName", "Reads");
        iam("DeleteUser", "UserName", swapped);
        refused("GetUser", "UserName", name).body("ErrorResponse.Error.Message",
                equalTo("The user with name " + name + " cannot be found."));
    }

    @Test
    void aRoleAnswersToItsNameInOtherLetters() {
        cleanup.register(() -> EnforcementFixtures.removeRole(baseUri.getPort(), IAM, name));
        iam("CreateRole", "RoleName", name, "AssumeRolePolicyDocument", serviceTrust("lambda.amazonaws.com"));
        iam("PutRolePolicy", "RoleName", name, "PolicyName", "invoke", "PolicyDocument", IDENTITY_POLICY);

        assertEquals(name, iam("GetRole", "RoleName", swapped)
                .getString("GetRoleResponse.GetRoleResult.Role.RoleName"));
        XmlPath policy = iam("GetRolePolicy", "RoleName", swapped, "PolicyName", "INVOKE")
                .setRootPath("GetRolePolicyResponse.GetRolePolicyResult");
        assertEquals("INVOKE", policy.getString("PolicyName"));
        assertEquals(name, policy.getString("RoleName"));
        refused("GetRolePolicy", "RoleName", name, "PolicyName", "INVOKES").body("ErrorResponse.Error.Message",
                equalTo("The role policy with name INVOKES cannot be found."));
    }

    @Test
    void aGroupAndAnInstanceProfileAnswerToTheirNamesInOtherLetters() {
        cleanup.register(() -> EnforcementFixtures.removeGroup(baseUri.getPort(), IAM, name));
        cleanup.register(() -> EnforcementFixtures.removeInstanceProfile(baseUri.getPort(), IAM, name));
        iam("CreateGroup", "GroupName", name);
        iam("PutGroupPolicy", "GroupName", name, "PolicyName", "Bucket-Read", "PolicyDocument", IDENTITY_POLICY);
        iam("CreateInstanceProfile", "InstanceProfileName", name);

        assertEquals(name, iam("GetGroup", "GroupName", swapped)
                .getString("GetGroupResponse.GetGroupResult.Group.GroupName"));
        assertEquals("bucket-read", iam("GetGroupPolicy", "GroupName", name, "PolicyName", "bucket-read")
                .getString("GetGroupPolicyResponse.GetGroupPolicyResult.PolicyName"));
        assertEquals(name, iam("GetInstanceProfile", "InstanceProfileName", swapped)
                .getString("GetInstanceProfileResponse.GetInstanceProfileResult.InstanceProfile.InstanceProfileName"));
    }

    @Test
    void aManagedPolicyAnswersToItsArnWithTheNameInOtherLetters() {
        String arn = iam("CreatePolicy", "PolicyName", name, "Path", "/letters/", "PolicyDocument", IDENTITY_POLICY)
                .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), IAM, arn));

        assertEquals(arn, iam("GetPolicy", "PolicyArn", arn.replace(name, swapped))
                .getString("GetPolicyResponse.GetPolicyResult.Policy.Arn"));
        refused("GetPolicy", "PolicyArn", arn.replace("/letters/", "/LETTERS/"));
    }

    private static XmlPath iam(String action, String... parameters) {
        return query(baseUri.getPort(), IAM, action, parameters).statusCode(200).extract().xmlPath();
    }

    private static ValidatableResponse refused(String action, String... parameters) {
        return query(baseUri.getPort(), IAM, action, parameters).statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }
}
