package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cognitoidentity.CognitoIdentityClient;
import software.amazon.awssdk.services.cognitoidentity.model.CognitoIdentityProvider;
import software.amazon.awssdk.services.cognitoidentity.model.Credentials;
import software.amazon.awssdk.services.cognitoidentity.model.NotAuthorizedException;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sts.StsClient;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A user pool's users sign in through an identity pool, as those of a web application do: the calls of the identity
 * pool are anonymous, and the pools are not in Floci's default account.
 */
@QuarkusTest
class CognitoIdentityUserPoolSignInIntegrationTest {

    private static final String ACCOUNT = "222222222222";
    private static final String OTHER_ACCOUNT = "333333333333";
    private static final Region REGION = Region.US_EAST_1;
    private static final String PASSWORD = "Sign-In-Passw0rd!";

    @TestHTTPResource
    URI endpoint;

    @ParameterizedTest(name = "the user pool is in account {0}")
    @ValueSource(strings = {ACCOUNT, OTHER_ACCOUNT})
    void aUserPoolsLoginGivesTheCredentialsOfTheAuthenticatedRole(String userPoolAccount) {
        String name = "sign-in-" + UUID.randomUUID();
        try (CognitoIdentityClient identities = AwsTestClients.create(CognitoIdentityClient.builder(), ACCOUNT, REGION,
                endpoint);
             IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, REGION, endpoint);
             CognitoIdentityClient browser = browser()) {
            String userPool = userPools(userPoolAccount, "CreateUserPool", Map.of("PoolName", name))
                    .path("UserPool.Id");
            String app = appClient(userPoolAccount, userPool, name);
            String provider = "cognito-idp." + REGION + ".amazonaws.com/" + userPool;
            String pool = identities.createIdentityPool(r -> r.identityPoolName(name)
                    .allowUnauthenticatedIdentities(false)
                    .cognitoIdentityProviders(p -> p.providerName(provider).clientId(app).serverSideTokenCheck(true)))
                    .identityPoolId();
            // Trusts the pool's users who signed in with this user pool, and nobody else.
            String role = iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument("""
                    {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Principal": {"Federated": "cognito-identity.amazonaws.com"},
                      "Action": "sts:AssumeRoleWithWebIdentity",
                      "Condition": {
                        "StringEquals": {"cognito-identity.amazonaws.com:aud": "%s"},
                        "ForAnyValue:StringLike": {"cognito-identity.amazonaws.com:amr": "%s:CognitoSignIn:*"}}}]}
                    """.formatted(pool, provider))).role().arn();
            try {
                identities.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("authenticated", role)));
                Map<String, String> alice = signIn(userPoolAccount, userPool, app, "alice");
                Map<String, String> bob = signIn(userPoolAccount, userPool, app, "bob");

                String identity = browser.getId(r -> r.identityPoolId(pool)
                        .logins(Map.of(provider, alice.get("IdToken")))).identityId();
                Credentials issued = browser.getCredentialsForIdentity(r -> r.identityId(identity)
                        .logins(Map.of(provider, alice.get("IdToken")))).credentials();

                try (StsClient session = StsClient.builder().endpointOverride(endpoint).region(REGION)
                        .credentialsProvider(StaticCredentialsProvider.create(AwsSessionCredentials.create(
                                issued.accessKeyId(), issued.secretKey(), issued.sessionToken()))).build()) {
                    assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + name + "/CognitoIdentityCredentials",
                            session.getCallerIdentity().arn());
                }
                String token = browser.getOpenIdToken(r -> r.identityId(identity)
                        .logins(Map.of(provider, alice.get("IdToken")))).token();
                try (StsClient basicFlow = StsClient.builder().endpointOverride(endpoint).region(REGION)
                        .credentialsProvider(AnonymousCredentialsProvider.create()).build()) {
                    assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + name + "/basic",
                            basicFlow.assumeRoleWithWebIdentity(r -> r.roleArn(role).roleSessionName("basic")
                                    .webIdentityToken(token)).assumedRoleUser().arn());
                }
                assertRefused("Logins don't match. Please include at least one valid login for this identity or"
                        + " identity pool.", browser, identity, provider, bob.get("IdToken"));
                assertRefused("Invalid login token. Missing a required claim: aud", browser, identity, provider,
                        alice.get("AccessToken"));
                userPools(userPoolAccount, "AdminUserGlobalSignOut", Map.of("UserPoolId", userPool,
                        "Username", "alice"));
                assertRefused("Token is inactive", browser, identity, provider, alice.get("IdToken"));
            } finally {
                iam.deleteRole(r -> r.roleName(name));
                identities.deleteIdentityPool(r -> r.identityPoolId(pool));
                userPools(userPoolAccount, "DeleteUserPool", Map.of("UserPoolId", userPool));
            }
        }
    }

    /**
     * An account can choose the IDs of its user pool and app client by a tag, those that an identity pool of another
     * account names too. Its users do not get in with them, also when the user pool that was meant is gone.
     */
    @Test
    void anotherAccountsUserPoolCountsOnlyByAnAppClientWhoseIdFlociMadeUp() {
        String name = "sign-in-" + UUID.randomUUID();
        String impostor = "444444444444";
        try (CognitoIdentityClient identities = AwsTestClients.create(CognitoIdentityClient.builder(), ACCOUNT, REGION,
                endpoint);
             CognitoIdentityClient browser = browser()) {
            String userPool = userPools(OTHER_ACCOUNT, "CreateUserPool", Map.of("PoolName", name))
                    .path("UserPool.Id");
            String app = appClient(OTHER_ACCOUNT, userPool, name);
            userPools(impostor, "CreateUserPool", Map.of("PoolName", name, "UserPoolTags", Map.of(
                    "floci:override-id", userPool, "floci:override-cognito-client-id", "use-name")));
            assertEquals(app, appClient(impostor, userPool, app));
            String provider = "cognito-idp." + REGION + ".amazonaws.com/" + userPool;
            String oneClient = identityPool(identities, name, p -> p.providerName(provider).clientId(app));
            String anyClient = identityPool(identities, name, p -> p.providerName(provider));
            String alice = signIn(OTHER_ACCOUNT, userPool, app, "alice").get("IdToken");
            String mallory = signIn(impostor, userPool, app, "mallory").get("IdToken");

            assertDoesNotThrow(() -> browser.getId(r -> r.identityPoolId(oneClient).logins(Map.of(provider, alice))));
            assertNotVerified(browser, anyClient, provider, alice);
            assertNotVerified(browser, oneClient, provider, mallory);
            userPools(OTHER_ACCOUNT, "DeleteUserPool", Map.of("UserPoolId", userPool));
            assertNotVerified(browser, oneClient, provider, mallory);

            userPools(impostor, "DeleteUserPool", Map.of("UserPoolId", userPool));
            identities.deleteIdentityPool(r -> r.identityPoolId(oneClient));
            identities.deleteIdentityPool(r -> r.identityPoolId(anyClient));
        }
    }

    private CognitoIdentityClient browser() {
        return CognitoIdentityClient.builder().endpointOverride(endpoint).region(REGION)
                .credentialsProvider(AnonymousCredentialsProvider.create()).build();
    }

    private static String identityPool(CognitoIdentityClient identities, String name,
                                       Consumer<CognitoIdentityProvider.Builder> userPool) {
        return identities.createIdentityPool(r -> r.identityPoolName(name).allowUnauthenticatedIdentities(false)
                .cognitoIdentityProviders(userPool)).identityPoolId();
    }

    private static String appClient(String account, String userPool, String name) {
        return userPools(account, "CreateUserPoolClient", Map.of("UserPoolId", userPool, "ClientName", name,
                "ExplicitAuthFlows", List.of("ALLOW_ADMIN_USER_PASSWORD_AUTH", "ALLOW_REFRESH_TOKEN_AUTH")))
                .path("UserPoolClient.ClientId");
    }

    /** The tokens of a new user who signs in to the user pool. */
    private static Map<String, String> signIn(String account, String userPool, String app, String user) {
        userPools(account, "AdminCreateUser", Map.of("UserPoolId", userPool, "Username", user,
                "MessageAction", "SUPPRESS"));
        userPools(account, "AdminSetUserPassword", Map.of("UserPoolId", userPool, "Username", user,
                "Password", PASSWORD, "Permanent", true));
        return userPools(account, "AdminInitiateAuth", Map.of("UserPoolId", userPool, "ClientId", app,
                "AuthFlow", "ADMIN_USER_PASSWORD_AUTH",
                "AuthParameters", Map.of("USERNAME", user, "PASSWORD", PASSWORD)))
                .path("AuthenticationResult");
    }

    private static ExtractableResponse<Response> userPools(String account, String action,
                                                           Map<String, Object> request) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/" + REGION
                        + "/cognito-idp/aws4_request, SignedHeaders=host, Signature=0")
                .body(JacksonConfig.jsonMapper().writeValueAsString(request))
                .when().post("/").then().statusCode(200).extract();
    }

    private static void assertNotVerified(CognitoIdentityClient browser, String identityPool, String provider,
                                          String token) {
        NotAuthorizedException refused = assertThrows(NotAuthorizedException.class, () -> browser
                .getId(r -> r.identityPoolId(identityPool).logins(Map.of(provider, token))));
        assertEquals("Invalid login token. Token signature invalid.", refused.awsErrorDetails().errorMessage());
    }

    private static void assertRefused(String message, CognitoIdentityClient browser, String identity, String provider,
                                      String token) {
        NotAuthorizedException refused = assertThrows(NotAuthorizedException.class, () -> browser
                .getCredentialsForIdentity(r -> r.identityId(identity).logins(Map.of(provider, token))));
        assertEquals(message, refused.awsErrorDetails().errorMessage());
    }
}
