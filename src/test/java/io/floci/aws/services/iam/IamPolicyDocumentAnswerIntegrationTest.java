package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamDocuments;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The form IAM answers with a policy document in. AWS documents it as "URL-encoded compliant with RFC 3986". Its
 * Emulator Evaluation Suite records the encoded text ({@code create-policy-version-policy-arn-length-edge}), a
 * percent sign of the document encoded again ({@code
 * check_percent_escape_in_policy_value_kept_and_in_policy_name_rejected}),
 * a role's trust policy written again by every read of the role ({@code
 * instance-profile-explicit-path-tags-launches-an-instance-delete-refused-with-role-and-not-found}) and a policy's
 * versions from the newest on ({@code pg-list-policy-versions-marker-walk}).
 */
@QuarkusTest
class IamPolicyDocumentAnswerIntegrationTest {

    private static final String IAM = auth("test", "iam");
    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Action\":\"sqs:ListQueues\",\"Resource\":\"*\"}]}";
    private static final String ENCODED = "%7B%22Version%22%3A%222012-10-17%22%2C%22Statement%22%3A%5B%7B%22Effect%22"
            + "%3A%22Deny%22%2C%22Action%22%3A%22sqs%3AListQueues%22%2C%22Resource%22%3A%22%2A%22%7D%5D%7D";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("document-");

    @ParameterizedTest
    @ValueSource(strings = {"User", "Role", "Group"})
    void anEmbeddedPolicyIsPercentEncoded(String type) {
        create(type);
        iam("Put" + type + "Policy", type + "Name", name, "PolicyName", "p", "PolicyDocument", DOCUMENT);

        assertEquals(ENCODED, embedded(type));
        assertEquals(ENCODED, iam("GetAccountAuthorizationDetails", "Filter.member.1", type).getString(
                "GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult." + type
                        + "DetailList.member.find { it." + type + "Name == '" + name + "' }." + type
                        + "PolicyList.member.PolicyDocument"));
    }

    @Test
    void aPercentSignOfADocumentIsEncodedAgain() {
        String document = DOCUMENT.replace("\"Resource\":\"*\"", "\"Resource\":\"arn:aws:sqs:*:*:a%2Fb c~d+e\"");
        create("User");
        iam("PutUserPolicy", "UserName", name, "PolicyName", "p", "PolicyDocument", document);

        String encoded = embedded("User");
        assertTrue(encoded.contains("a%252Fb%20c~d%2Be"), encoded);
        assertEquals(document, IamDocuments.decoded(encoded));
    }

    @Test
    void aRolesTrustPolicyIsAnsweredAsSentByItsCreateAndInOneFormByEachRead() {
        String path = "/" + name + "/";
        String sent = "{\"Statement\": [{\"Action\": [\"sts:AssumeRole\"], \"Effect\": \"Allow\",\n \"Principal\": "
                + "{\"Service\": [\"ec2.amazonaws.com\"]}, \"Sid\": \"\"}], \"Version\": \"2012-10-17\"}";
        String read = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"\",\"Effect\":\"Allow\",\"Principal\":"
                + "{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        cleanup.register(() -> EnforcementFixtures.removeInstanceProfile(baseUri.getPort(), IAM, name));
        cleanup.register(() -> EnforcementFixtures.removeRole(baseUri.getPort(), IAM, name));

        assertEquals(sent, trust(iam("CreateRole", "RoleName", name, "Path", path, "AssumeRolePolicyDocument", sent),
                "CreateRoleResponse.CreateRoleResult.Role"));

        assertEquals(read, trust(iam("GetRole", "RoleName", name), "GetRoleResponse.GetRoleResult.Role"));
        assertEquals(read, trust(iam("ListRoles", "PathPrefix", path),
                "ListRolesResponse.ListRolesResult.Roles.member"));
        assertEquals(read, trust(iam("UpdateRoleDescription", "RoleName", name, "Description", "d"),
                "UpdateRoleDescriptionResponse.UpdateRoleDescriptionResult.Role"));
        assertEquals(read, trust(iam("GetAccountAuthorizationDetails", "Filter.member.1", "Role"),
                "GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult.RoleDetailList.member"
                        + ".find { it.RoleName == '" + name + "' }"));
        iam("CreateInstanceProfile", "InstanceProfileName", name, "Path", path);
        iam("AddRoleToInstanceProfile", "InstanceProfileName", name, "RoleName", name);
        assertEquals(read, trust(iam("GetInstanceProfile", "InstanceProfileName", name),
                "GetInstanceProfileResponse.GetInstanceProfileResult.InstanceProfile.Roles.member"));
        assertEquals(read, trust(iam("ListInstanceProfiles", "PathPrefix", path),
                "ListInstanceProfilesResponse.ListInstanceProfilesResult.InstanceProfiles.member.Roles.member"));
        assertEquals(read, trust(iam("ListInstanceProfilesForRole", "RoleName", name),
                "ListInstanceProfilesForRoleResponse.ListInstanceProfilesForRoleResult.InstanceProfiles.member"
                        + ".Roles.member"));
    }

    @Test
    void onlyAReadOfOneVersionGivesItsDocumentAndTheNewestIsListedFirst() {
        String arn = iam("CreatePolicy", "PolicyName", name, "PolicyDocument", DOCUMENT)
                .getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), IAM, arn));
        for (int version = 2; version <= 10; version++) {
            if (version > 5) {
                iam("DeletePolicyVersion", "PolicyArn", arn, "VersionId", "v" + (version - 5));
            }
            XmlPath created = iam("CreatePolicyVersion", "PolicyArn", arn, "PolicyDocument", DOCUMENT,
                    "SetAsDefault", "true")
                    .setRootPath("CreatePolicyVersionResponse.CreatePolicyVersionResult.PolicyVersion");
            assertEquals("v" + version, created.getString("VersionId"));
            assertEquals(0, created.getInt("Document.size()"));
        }

        String versions = "ListPolicyVersionsResponse.ListPolicyVersionsResult";
        XmlPath all = iam("ListPolicyVersions", "PolicyArn", arn).setRootPath(versions);
        assertEquals(List.of("v10", "v9", "v8", "v7", "v6"), all.getList("Versions.member.VersionId"));
        assertEquals(0, all.getInt("Versions.member.Document.size()"));

        XmlPath first = iam("ListPolicyVersions", "PolicyArn", arn, "MaxItems", "1").setRootPath(versions);
        assertEquals("v10", first.getString("Versions.member.VersionId"));
        iam("DeletePolicyVersion", "PolicyArn", arn, "VersionId", "v9");
        XmlPath rest = iam("ListPolicyVersions", "PolicyArn", arn, "MaxItems", "3", "Marker",
                first.getString("Marker")).setRootPath(versions);
        assertEquals(List.of("v8", "v7", "v6"), rest.getList("Versions.member.VersionId"));
        assertEquals("false", rest.getString("IsTruncated"));

        assertEquals(ENCODED, iam("GetPolicyVersion", "PolicyArn", arn, "VersionId", "v10")
                .getString("GetPolicyVersionResponse.GetPolicyVersionResult.PolicyVersion.Document"));
        assertEquals(ENCODED, iam("GetAccountAuthorizationDetails", "Filter.member.1", "LocalManagedPolicy")
                .getString("GetAccountAuthorizationDetailsResponse.GetAccountAuthorizationDetailsResult.Policies.member"
                        + ".find { it.Arn == '" + arn + "' }.PolicyVersionList.member.find { it.VersionId == 'v10' }"
                        + ".Document"));
    }

    private void create(String type) {
        cleanup.register(() -> {
            switch (type) {
                case "User" -> EnforcementFixtures.removeUser(baseUri.getPort(), IAM, name);
                case "Role" -> EnforcementFixtures.removeRole(baseUri.getPort(), IAM, name);
                default -> EnforcementFixtures.removeGroup(baseUri.getPort(), IAM, name);
            }
        });
        if (type.equals("Role")) {
            iam("CreateRole", "RoleName", name, "AssumeRolePolicyDocument", serviceTrust("lambda.amazonaws.com"));
        } else {
            iam("Create" + type, type + "Name", name);
        }
    }

    private String embedded(String type) {
        String operation = "Get" + type + "Policy";
        return iam(operation, type + "Name", name, "PolicyName", "p")
                .getString(operation + "Response." + operation + "Result.PolicyDocument");
    }

    private static String trust(XmlPath answer, String role) {
        return IamDocuments.decoded(answer.getString(role + ".AssumeRolePolicyDocument"));
    }

    private static XmlPath iam(String action, String... parameters) {
        return query(baseUri.getPort(), IAM, action, parameters).statusCode(200).extract().xmlPath();
    }
}
