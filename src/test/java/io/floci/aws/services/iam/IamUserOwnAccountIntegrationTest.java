package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/** An IAM user and a role's session work on what their own account has, where that is not the default account. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamUserOwnAccountIntegrationTest {

    private static final String ACCOUNT = "868799000003";
    private static final String DEFAULT = auth("000000000000", "iam");
    private static final String ROOT = auth(ACCOUNT, "iam");
    private static final String ANYTHING = policyOf(statement("Allow", "*", "*"));

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aSamlProviderIsRegisteredInTheAccountOfTheUser() {
        int port = baseUri.getPort();
        String userName = EnforcementFixtures.uniqueName("own-account");
        String user = auth(EnforcementFixtures.createUser(cleanup, port, ROOT, userName).accessKeyId(), "iam");
        EnforcementFixtures.putUserPolicy(port, ROOT, userName, "inline", ANYTHING);
        String name = EnforcementFixtures.uniqueName("own-idp");
        String arn = registeredInItsAccount(name);

        query(port, user, "CreateSAMLProvider", "Name", name, "SAMLMetadataDocument",
                SamlMetadata.forEntity("https://a.test")).statusCode(200)
                .body("CreateSAMLProviderResponse.CreateSAMLProviderResult.SAMLProviderArn", equalTo(arn));

        query(port, DEFAULT, "ListSAMLProviders").statusCode(200).body(not(containsString(name)));
        query(port, user, "ListSAMLProviders").statusCode(200).body(containsString(arn));
        query(port, user, "UpdateSAMLProvider", "SAMLProviderArn", arn, "SAMLMetadataDocument",
                SamlMetadata.forEntity("https://b.test")).statusCode(200);
        query(port, user, "TagSAMLProvider", "SAMLProviderArn", arn, "Tags.member.1.Key", "team",
                "Tags.member.1.Value", "a").statusCode(200);
        query(port, user, "ListSAMLProviderTags", "SAMLProviderArn", arn).statusCode(200).body(containsString("team"));
        query(port, user, "UntagSAMLProvider", "SAMLProviderArn", arn, "TagKeys.member.1", "team").statusCode(200);
        query(port, user, "GetSAMLProvider", "SAMLProviderArn", arn).statusCode(200)
                .body(containsString("https://b.test"));
        query(port, ROOT, "GetSAMLProvider", "SAMLProviderArn", arn).statusCode(200)
                .body(containsString("https://b.test")).body(not(containsString("team")));
        query(port, user, "DeleteSAMLProvider", "SAMLProviderArn", arn).statusCode(200);
        query(port, ROOT, "GetSAMLProvider", "SAMLProviderArn", arn).statusCode(404);
    }

    @Test
    void aSamlProviderIsRegisteredInTheAccountOfTheRolesSession() {
        int port = baseUri.getPort();
        String role = EnforcementFixtures.createRole(cleanup, port, ACCOUNT, "/",
                EnforcementFixtures.uniqueName("own-role"), ANYTHING);
        EnforcementFixtures.Session session = EnforcementFixtures.assumeRole(port, ACCOUNT, role);
        String name = EnforcementFixtures.uniqueName("session-idp");
        String arn = registeredInItsAccount(name);

        given().port(port).header("Authorization", auth(session.accessKeyId(), "iam"))
                .header("X-Amz-Security-Token", session.sessionToken()).formParam("Action", "CreateSAMLProvider")
                .formParam("Name", name)
                .formParam("SAMLMetadataDocument", SamlMetadata.forEntity("https://a.test"))
                .when().post("/").then()
                .statusCode(200)
                .body("CreateSAMLProviderResponse.CreateSAMLProviderResult.SAMLProviderArn", equalTo(arn));

        query(port, ROOT, "GetSAMLProvider", "SAMLProviderArn", arn).statusCode(200)
                .body(containsString("https://a.test"));
        query(port, DEFAULT, "ListSAMLProviders").statusCode(200).body(not(containsString(name)));
    }

    /** The ARN of the provider {@code name} in {@link #ACCOUNT}, removed after the test wherever it was registered. */
    private String registeredInItsAccount(String name) {
        int port = baseUri.getPort();
        String arn = "arn:aws:iam::" + ACCOUNT + ":saml-provider/" + name;
        cleanup.register(() -> query(port, ROOT, "DeleteSAMLProvider", "SAMLProviderArn", arn));
        cleanup.register(() -> query(port, DEFAULT, "DeleteSAMLProvider", "SAMLProviderArn",
                "arn:aws:iam::000000000000:saml-provider/" + name));
        return arn;
    }
}
