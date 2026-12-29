package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/** An IAM user works on what its own account has, where that is not the default account. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamUserOwnAccountIntegrationTest {

    private static final String ACCOUNT = "868799000003";
    private static final String DEFAULT = auth("000000000000", "iam");
    private static final String ROOT = auth(ACCOUNT, "iam");

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aSamlProviderIsRegisteredInTheAccountOfTheUser() {
        String user = user();
        String name = EnforcementFixtures.uniqueName("own-idp-");
        String arn = "arn:aws:iam::" + ACCOUNT + ":saml-provider/" + name;
        String elsewhere = "arn:aws:iam::000000000000:saml-provider/" + name;
        cleanup.register(() -> iam(ROOT, "DeleteSAMLProvider", "SAMLProviderArn", arn));
        cleanup.register(() -> iam(DEFAULT, "DeleteSAMLProvider", "SAMLProviderArn", elsewhere));

        iam(user, "CreateSAMLProvider", "Name", name, "SAMLMetadataDocument", SamlMetadata.forEntity("https://a.test"))
                .statusCode(200).body("CreateSAMLProviderResponse.CreateSAMLProviderResult.SAMLProviderArn",
                        equalTo(arn));

        iam(DEFAULT, "ListSAMLProviders").statusCode(200).body(not(containsString(name)));
        iam(user, "ListSAMLProviders").statusCode(200).body(containsString(arn));
        iam(user, "UpdateSAMLProvider", "SAMLProviderArn", arn, "SAMLMetadataDocument",
                SamlMetadata.forEntity("https://b.test")).statusCode(200);
        iam(user, "TagSAMLProvider", "SAMLProviderArn", arn, "Tags.member.1.Key", "team", "Tags.member.1.Value", "a")
                .statusCode(200);
        iam(user, "ListSAMLProviderTags", "SAMLProviderArn", arn).statusCode(200).body(containsString("team"));
        iam(user, "UntagSAMLProvider", "SAMLProviderArn", arn, "TagKeys.member.1", "team").statusCode(200);
        iam(ROOT, "GetSAMLProvider", "SAMLProviderArn", arn).statusCode(200).body(containsString("https://b.test"))
                .body(not(containsString("team")));
        iam(user, "DeleteSAMLProvider", "SAMLProviderArn", arn).statusCode(200);
        iam(ROOT, "GetSAMLProvider", "SAMLProviderArn", arn).statusCode(404);
    }

    @Test
    void theServicesAUserAsksForAreThoseOfItsAccount() {
        String user = user();
        String name = EnforcementFixtures.uniqueName("own-role-");
        String role = "arn:aws:iam::" + ACCOUNT + ":role/" + name;
        cleanup.register(() -> iam(ROOT, "DeleteRole", "RoleName", name));
        cleanup.register(() -> iam(ROOT, "DeleteRolePolicy", "RoleName", name, "PolicyName", "inline"));
        iam(ROOT, "CreateRole", "RoleName", name, "AssumeRolePolicyDocument",
                EnforcementFixtures.serviceTrust("ec2.amazonaws.com")).statusCode(200);
        iam(ROOT, "PutRolePolicy", "RoleName", name, "PolicyName", "inline", "PolicyDocument",
                policyOf(statement("Allow", "sqs:SendMessage", "*"))).statusCode(200);

        String job = iam(user, "GenerateServiceLastAccessedDetails", "Arn", role).statusCode(200).extract().path(
                "GenerateServiceLastAccessedDetailsResponse.GenerateServiceLastAccessedDetailsResult.JobId");
        iam(ROOT, "GetServiceLastAccessedDetails", "JobId", job).statusCode(200).body(containsString("sqs"));
        iam(user, "GetServiceLastAccessedDetails", "JobId", job).statusCode(200).body(containsString("sqs"));
        iam(user, "GetServiceLastAccessedDetailsWithEntities", "JobId", job, "ServiceNamespace", "sqs").statusCode(200);
        iam(DEFAULT, "GetServiceLastAccessedDetails", "JobId", job).statusCode(404);
        iam(user, "ListPoliciesGrantingServiceAccess", "Arn", role, "ServiceNamespaces.member.1", "sqs")
                .statusCode(200).body(containsString("inline"));
    }

    private String user() {
        String name = EnforcementFixtures.uniqueName("own-account-");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), ROOT, name).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), ROOT, name, "inline",
                policyOf(statement("Allow", "*", "*")));
        return auth(key, "iam");
    }

    private ValidatableResponse iam(String caller, String action, String... parameters) {
        return EnforcementFixtures.query(baseUri.getPort(), caller, action, parameters);
    }
}
