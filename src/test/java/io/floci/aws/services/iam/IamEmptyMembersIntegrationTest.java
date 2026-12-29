package io.floci.aws.services.iam;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.IamTestPolicies.IDENTITY_POLICY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The members IAM answers with where they hold nothing. AWS's Emulator Evaluation Suite records an empty
 * {@code Tags} in every answer of {@code GetPolicy}, {@code GetInstanceProfile}, {@code GetOpenIDConnectProvider},
 * {@code GetSAMLProvider} and {@code GetServerCertificate} for an entity without tags, none for a role or a user,
 * and an empty {@code RoleLastUsed} for a role that was not used.
 */
@QuarkusTest
class IamEmptyMembersIntegrationTest {

    private static final String IAM = auth("test", "iam");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("empty-");

    @Test
    void aPolicyWithoutTagsHasAnEmptyTagListWhenItIsRead() {
        XmlPath created = iam("CreatePolicy", "PolicyName", name, "PolicyDocument", IDENTITY_POLICY)
                .setRootPath("CreatePolicyResponse.CreatePolicyResult.Policy");
        String arn = created.getString("Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), IAM, arn));
        assertMember("Tags", 0, created);

        for (String policy : List.of(arn, "arn:aws:iam::aws:policy/ReadOnlyAccess")) {
            assertEmpty("Tags", iam("GetPolicy", "PolicyArn", policy)
                    .setRootPath("GetPolicyResponse.GetPolicyResult.Policy"));
        }
    }

    @Test
    void aRoleHasAnEmptyLastUseAndNoTagListAndItsInstanceProfileAnEmptyTagList() {
        cleanup.register(() -> EnforcementFixtures.removeInstanceProfile(baseUri.getPort(), IAM, name));
        cleanup.register(() -> EnforcementFixtures.removeRole(baseUri.getPort(), IAM, name));
        XmlPath created = iam("CreateRole", "RoleName", name, "AssumeRolePolicyDocument",
                serviceTrust("ec2.amazonaws.com")).setRootPath("CreateRoleResponse.CreateRoleResult.Role");
        assertMember("RoleLastUsed", 0, created);
        XmlPath role = iam("GetRole", "RoleName", name).setRootPath("GetRoleResponse.GetRoleResult.Role");
        assertEmpty("RoleLastUsed", role);
        assertMember("Tags", 0, role);

        assertMember("Tags", 0, iam("CreateInstanceProfile", "InstanceProfileName", name)
                .setRootPath("CreateInstanceProfileResponse.CreateInstanceProfileResult.InstanceProfile"));
        iam("AddRoleToInstanceProfile", "InstanceProfileName", name, "RoleName", name);
        XmlPath profile = iam("GetInstanceProfile", "InstanceProfileName", name)
                .setRootPath("GetInstanceProfileResponse.GetInstanceProfileResult.InstanceProfile");
        assertEmpty("Tags", profile);
        assertMember("Roles.member.Tags", 0, profile);
        assertMember("Roles.member.RoleLastUsed", 0, profile);
    }

    @Test
    void aServerCertificateWithoutTagsHasAnEmptyTagListWhenItIsRead() {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator().generateSelfSignedCertificate(
                "certs.test.local", List.of(), KeyAlgorithm.EC_prime256v1);
        XmlPath uploaded = iam("UploadServerCertificate", "ServerCertificateName", name, "CertificateBody",
                pair.certificatePem(), "PrivateKey", pair.privateKeyPem())
                .setRootPath("UploadServerCertificateResponse.UploadServerCertificateResult");
        cleanup.register(() -> iam("DeleteServerCertificate", "ServerCertificateName", name));
        assertMember("Tags", 0, uploaded);
        assertEmpty("Tags", iam("GetServerCertificate", "ServerCertificateName", name)
                .setRootPath("GetServerCertificateResponse.GetServerCertificateResult.ServerCertificate"));
    }

    /**
     * The entry of a provider in its list tells whether trusted identity propagation is on, which
     * {@code check_oidc_context_provider_update_replaces_whole_and_remove_clears} records for a context provider
     * that is set and taken off again.
     */
    @Test
    void anOidcProvidersEntryTellsWhetherItPropagatesIdentities() {
        String arn = iam("CreateOpenIDConnectProvider", "Url", "https://" + name + ".example.com",
                "ThumbprintList.member.1", "3f".repeat(20)).getString(
                "CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult.OpenIDConnectProviderArn");
        cleanup.register(() -> iam("DeleteOpenIDConnectProvider", "OpenIDConnectProviderArn", arn));

        XmlPath provider = iam("GetOpenIDConnectProvider", "OpenIDConnectProviderArn", arn)
                .setRootPath("GetOpenIDConnectProviderResponse.GetOpenIDConnectProviderResult");
        assertEmpty("Tags", provider);
        assertEmpty("ClientIDList", provider);
        assertEquals("false", oidcEntry(arn));

        iam("UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", arn, "ContextProvider.SubjectSourceKey", "sub",
                "ContextProvider.SubjectTypeValue", "workload");
        assertEquals("true", oidcEntry(arn));
        iam("UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", arn, "RemoveContextProvider", "true");
        assertEquals("false", oidcEntry(arn));
    }

    @Test
    void aSamlProvidersEntryGivesItsTimesAndWhetherItPropagatesIdentities() {
        String arn = iam("CreateSAMLProvider", "Name", name, "SAMLMetadataDocument",
                SamlMetadata.forEntity("https://idp.example.com/" + name))
                .getString("CreateSAMLProviderResponse.CreateSAMLProviderResult.SAMLProviderArn");
        cleanup.register(() -> iam("DeleteSAMLProvider", "SAMLProviderArn", arn));

        XmlPath provider = iam("GetSAMLProvider", "SAMLProviderArn", arn)
                .setRootPath("GetSAMLProviderResponse.GetSAMLProviderResult");
        assertEmpty("Tags", provider);
        assertEmpty("PrivateKeyList", provider);

        XmlPath entry = iam("ListSAMLProviders").setRootPath(
                "ListSAMLProvidersResponse.ListSAMLProvidersResult.SAMLProviderList.member.find { it.Arn == '" + arn
                        + "' }");
        assertEquals("false", entry.getString("IsTrustedIdentityPropagationEnabled"));
        assertFalse(entry.getString("CreateDate").isEmpty());
        assertEquals(provider.getString("CreateDate"), entry.getString("CreateDate"));
        assertEquals(provider.getString("ValidUntil"), entry.getString("ValidUntil"));
    }

    private static String oidcEntry(String arn) {
        return iam("ListOpenIDConnectProviders").getString("ListOpenIDConnectProvidersResponse"
                + ".ListOpenIDConnectProvidersResult.OpenIDConnectProviderList.member.find { it.Arn == '" + arn
                + "' }.IsTrustedIdentityPropagationEnabled");
    }

    private static void assertEmpty(String member, XmlPath answer) {
        assertMember(member, 1, answer);
        assertEquals("", answer.getString(member));
    }

    private static void assertMember(String member, int count, XmlPath answer) {
        assertEquals(count, answer.getInt(member + ".size()"), member);
    }

    private static XmlPath iam(String action, String... parameters) {
        return query(baseUri.getPort(), IAM, action, parameters).statusCode(200).extract().xmlPath();
    }
}
