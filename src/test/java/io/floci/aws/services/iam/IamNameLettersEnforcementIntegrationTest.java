package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request that writes an IAM name in other letters than it was created with is decided on the entity it is served
 * from: by the ARN that entity has, its tags and its boundary, and an {@code iam:PolicyARN} or
 * {@code iam:PermissionsBoundary} by the ARN of the policy it names.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamNameLettersEnforcementIntegrationTest {

    private static final String ADMIN = auth("test", "iam");
    private static final String ALLOW_ALL = statement("Allow", "iam:*", "*");
    private static final String ADMINISTRATOR = AwsManagedPolicies.arnPrefix("aws") + "/AdministratorAccess";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("Letters-");
    private final String swapped = name.toUpperCase();
    private String caller;

    @BeforeEach
    void createCaller() {
        caller = uniqueName("caller-");
    }

    @Test
    void anAllowOnTheUserReachesItAndADenyHolds() {
        String arn = admin("CreateUser", "UserName", name).getString("CreateUserResponse.CreateUserResult.User.Arn");
        cleanup.register(() -> EnforcementFixtures.removeUser(baseUri.getPort(), ADMIN, name));

        UserCredentials scoped = callerWith(statement("Allow", "iam:GetUser", arn));
        assertEquals(name, query(baseUri.getPort(), auth(scoped.accessKeyId(), "iam"), "GetUser", "UserName", swapped)
                .statusCode(200).extract().xmlPath().getString("GetUserResponse.GetUserResult.User.UserName"));
        denied(scoped, "GetUser", "UserName", swapped + "2");

        caller = uniqueName("caller-");
        UserCredentials barred = callerWith(ALLOW_ALL + "," + statement("Deny", "iam:DeleteUser", arn));
        denied(barred, "DeleteUser", "UserName", swapped);
        denied(barred, "DeleteUser", "UserName", name);
    }

    @Test
    void aConditionReadsTheTagsOfTheRole() {
        createRole("Tags.member.1.Key", "stage", "Tags.member.1.Value", "live");
        UserCredentials barred = callerWith(ALLOW_ALL + "," + """
                {"Effect":"Deny","Action":"iam:PutRolePolicy","Resource":"*",
                 "Condition":{"StringEquals":{"iam:ResourceTag/stage":"live"}}}""");

        denied(barred, "PutRolePolicy", "RoleName", swapped, "PolicyName", "reads", "PolicyDocument", IDENTITY_POLICY);
    }

    @Test
    void passingTheRoleIsDecidedOnItsArn() {
        String role = createRole();
        String profile = uniqueName("profile-");
        admin("CreateInstanceProfile", "InstanceProfileName", profile);
        cleanup.register(() -> EnforcementFixtures.removeInstanceProfile(baseUri.getPort(), ADMIN, profile));
        UserCredentials barred = callerWith(ALLOW_ALL + "," + statement("Deny", "iam:PassRole", role));

        query(baseUri.getPort(), auth(barred.accessKeyId(), "iam"), "AddRoleToInstanceProfile",
                "InstanceProfileName", profile.toUpperCase(), "RoleName", swapped)
                .statusCode(403).body(containsString("iam:PassRole on resource: " + role));
        admin("AddRoleToInstanceProfile", "InstanceProfileName", profile.toUpperCase(), "RoleName", swapped);
        assertEquals(name, admin("GetInstanceProfile", "InstanceProfileName", profile).getString(
                "GetInstanceProfileResponse.GetInstanceProfileResult.InstanceProfile.Roles.member.RoleName"));
    }

    @Test
    void aConditionOnThePolicyNamesItByItsOwnArn() {
        createRole();
        UserCredentials barred = callerWith(ALLOW_ALL + "," + """
                {"Effect":"Deny","Action":"iam:AttachRolePolicy","Resource":"*",
                 "Condition":{"ArnEquals":{"iam:PolicyARN":"%1$s"}}},
                {"Effect":"Deny","Action":"iam:PutRolePermissionsBoundary","Resource":"*",
                 "Condition":{"StringEquals":{"iam:PermissionsBoundary":"%1$s"}}}""".formatted(ADMINISTRATOR));

        for (String arn : new String[] {ADMINISTRATOR, ADMINISTRATOR.replace("Administrator", "administrator")}) {
            denied(barred, "AttachRolePolicy", "RoleName", name, "PolicyArn", arn);
            denied(barred, "PutRolePermissionsBoundary", "RoleName", name, "PermissionsBoundary", arn);
        }
        query(baseUri.getPort(), auth(barred.accessKeyId(), "iam"), "AttachRolePolicy", "RoleName", name,
                "PolicyArn", AwsManagedPolicies.arnPrefix("aws") + "/readonlyaccess").statusCode(200);
    }

    @Test
    void aPolicyIsDecidedOnItsStoredArn() {
        String arn = admin("CreatePolicy", "PolicyName", name, "PolicyDocument", IDENTITY_POLICY)
                .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), ADMIN, arn));
        UserCredentials scoped = callerWith(statement("Allow", "iam:GetPolicy", arn));
        String other = arn.replace(name, swapped);

        query(baseUri.getPort(), auth(scoped.accessKeyId(), "iam"), "GetPolicy", "PolicyArn", other).statusCode(200)
                .body(containsString("<Arn>" + arn + "</Arn>"));
        denied(scoped, "DeletePolicy", "PolicyArn", other);
        caller = uniqueName("caller-");
        denied(callerWith(ALLOW_ALL + "," + statement("Deny", "iam:DeletePolicy", arn)),
                "DeletePolicy", "PolicyArn", other);
    }

    @Test
    void aConditionReadsTheTagsOfThePolicy() {
        String arn = admin("CreatePolicy", "PolicyName", name, "PolicyDocument", IDENTITY_POLICY,
                "Tags.member.1.Key", "stage", "Tags.member.1.Value", "live")
                .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), ADMIN, arn));
        UserCredentials barred = callerWith(ALLOW_ALL + "," + """
                {"Effect":"Deny","Action":"iam:DeletePolicy","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/stage":"live"}}}""");

        denied(barred, "DeletePolicy", "PolicyArn", arn.replace(name, swapped));
    }

    private String createRole(String... tags) {
        String[] parameters = new String[tags.length + 4];
        parameters[0] = "RoleName";
        parameters[1] = name;
        parameters[2] = "AssumeRolePolicyDocument";
        parameters[3] = serviceTrust("ec2.amazonaws.com");
        System.arraycopy(tags, 0, parameters, 4, tags.length);
        String arn = admin("CreateRole", parameters).getString("CreateRoleResponse.CreateRoleResult.Role.Arn");
        cleanup.register(() -> EnforcementFixtures.removeRole(baseUri.getPort(), ADMIN, name));
        return arn;
    }

    private UserCredentials callerWith(String statements) {
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), ADMIN, caller);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), ADMIN, caller, "grants", policyOf(statements));
        return credentials;
    }

    private static XmlPath admin(String action, String... parameters) {
        return query(baseUri.getPort(), ADMIN, action, parameters).statusCode(200).extract().xmlPath();
    }

    private static void denied(UserCredentials caller, String action, String... parameters) {
        query(baseUri.getPort(), auth(caller.accessKeyId(), "iam"), action, parameters)
                .statusCode(403).body(containsString("not authorized to perform: iam:" + action));
    }
}
