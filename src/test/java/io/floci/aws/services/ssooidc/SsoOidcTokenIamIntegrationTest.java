package io.floci.aws.services.ssooidc;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** {@code CreateTokenWithIAM} is checked on the application whose ARN its {@code clientId} is. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsoOidcTokenIamIntegrationTest {

    private static final String ACCOUNT = "000000000494";
    private static final String APPLICATIONS = "arn:aws:sso::" + ACCOUNT + ":application/ssoins-1234567890abcdef/apl-";
    private static final String MINE = APPLICATIONS + "1111111111111111";
    private static final String OTHER = APPLICATIONS + "2222222222222222";
    private static final String ACTION = "sso-oauth:CreateTokenWithIAM";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    /** Neither application exists, so a request whose check passes is answered that the client is invalid. */
    @Test
    void aTokenIsCheckedOnTheApplicationItIsFor() {
        String user = uniqueName("token-caller");
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user).accessKeyId();

        policy(user, statement("Allow", ACTION, MINE));
        token(caller, MINE).statusCode(401).body("error", equalTo("invalid_client"));
        token(caller, OTHER).statusCode(400).body(containsString("AccessDeniedException")).body(containsString(OTHER));

        policy(user, statement("Allow", ACTION, "*") + "," + statement("Deny", ACTION, MINE));
        token(caller, MINE).statusCode(400).body(containsString("AccessDeniedException")).body(containsString(MINE));
        token(caller, OTHER).statusCode(401).body("error", equalTo("invalid_client"));
    }

    private ValidatableResponse token(String principal, String application) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(principal, "sso-oauth"))
                .body("{\"clientId\":\"" + application + "\",\"grantType\":\"refresh_token\",\"refreshToken\":\"none\"}")
                .post("/token?aws_iam=t").then();
    }

    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "token",
                policyOf(statements));
    }
}
