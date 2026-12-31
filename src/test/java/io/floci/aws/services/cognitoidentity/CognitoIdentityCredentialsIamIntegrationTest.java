package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.services.iam.StsQueryHandler;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cognitoidentity.CognitoIdentityClient;
import software.amazon.awssdk.services.cognitoidentity.model.CognitoIdentityException;
import software.amazon.awssdk.services.cognitoidentity.model.Credentials;
import software.amazon.awssdk.services.cognitoidentity.model.GetOpenIdTokenForDeveloperIdentityResponse;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleWithWebIdentityResponse;
import software.amazon.awssdk.services.sts.model.StsException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class CognitoIdentityCredentialsIamIntegrationTest {
    private static final String PRINCIPAL = "cognito-identity.amazonaws.com";
    private static final String PROVIDER = "login.example.test";
    private static final String ASSUME = "\"sts:AssumeRoleWithWebIdentity\"";
    private static final String NOT_AUTHORIZED = "Not authorized to perform sts:AssumeRoleWithWebIdentity";
    private static final String NO_KEY = "Couldn't retrieve verification key from your identity provider, please"
            + " reference AssumeRoleWithWebIdentity documentation for requirements";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    /** The SDK signs neither GetId, GetOpenIdToken and GetCredentialsForIdentity nor AssumeRoleWithWebIdentity. */
    private final CognitoIdentityClient identities = account.client(CognitoIdentityClient.builder());
    private final StsClient sts = account.client(StsClient.builder());
    @Inject
    EksOidcService oidc;

    @Test
    void mixedTrustRoutesOtherOidcTokensThroughSignatureAndTrustVerification() {
        String issuer = oidc.newIssuerUrl("us-east-1");
        String provider = issuer.substring("https://".length());
        String pools = "{\"StringLike\":{\"" + PRINCIPAL + ":aud\":\"us-east-1:*\"}}";
        Role role = account.role(IamTestPolicies.both(federated(IamTestPolicies.trustIf(pools, PRINCIPAL, ASSUME)),
                federated(IamTestPolicies.trustIf(
                        IamTestPolicies.equal(provider + ":sub", "system:serviceaccount:default:app"),
                        "arn:aws:iam::" + account.id() + ":oidc-provider/" + provider, ASSUME))),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String token = serviceAccountToken(issuer, "app");
        AssumeRoleWithWebIdentityResponse response = exchange(role, token);
        assertEquals(issuer, response.provider());
        assertEquals("system:serviceaccount:default:app", response.subjectFromWebIdentityToken());
        assertAwsError("InvalidIdentityToken", 400,
                () -> exchange(role, token.substring(0, token.lastIndexOf('.')) + ".invalid"));
        assertAwsError("AccessDenied", 403, () -> exchange(role, serviceAccountToken(issuer, "other")));
        assertAwsError("InvalidIdentityToken", 400, () -> exchange(role, "stripped-of-all-jwt-fields"));
    }

    @Test
    void guestScopeDownClassicPermissionsSessionTokenAndTrustDenyAreEnforcedOnSignedRequests() {
        String bucket = "cognito-guest-" + account.id();
        String pool = pool();
        Role role = account.role(trust(pool), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        account.setPolicy(role, IamTestPolicies.both(
                IamTestPolicies.on("arn:aws:s3:::" + bucket + "/allowed", IamTestPolicies.allowIf(
                        "{\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\"" + pool
                                + "\"},\"ForAnyValue:StringEquals\":{\"" + PRINCIPAL
                                + ":amr\":\"unauthenticated\"}}", "\"s3:GetObject\"")),
                // Catches: a pool identity's session whose requests do not carry the provider it came from.
                IamTestPolicies.on(role.arn(), IamTestPolicies.allowIf(
                        IamTestPolicies.equal("aws:FederatedProvider", PRINCIPAL), "\"iam:GetRole\""))));
        identities.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("unauthenticated", role.arn())));
        S3Client s3 = account.client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(r -> r.bucket(bucket));
        s3.putObject(r -> r.bucket(bucket).key("allowed"), RequestBody.fromString("allowed-content"));
        s3.putObject(r -> r.bucket(bucket).key("denied"), RequestBody.fromString("private-content"));

        String identity = identities.getId(r -> r.identityPoolId(pool)).identityId();
        Credentials guest = identities.getCredentialsForIdentity(r -> r.identityId(identity)).credentials();
        AwsCredentials session = session(guest);
        S3Client guestS3 = account.client(S3Client.builder().forcePathStyle(true), session);
        assertEquals("allowed-content", guestS3.getObjectAsBytes(r -> r.bucket(bucket).key("allowed")).asUtf8String());
        assertAwsError("AccessDenied", 403, () -> guestS3.getObjectAsBytes(r -> r.bucket(bucket).key("denied")));
        assertAwsError("AccessDenied", 403, () -> roleArn(role, session));
        assertEquals("arn:aws:sts::" + account.id() + ":assumed-role/" + role.roleName()
                        + "/CognitoIdentityCredentials",
                account.client(StsClient.builder(), session).getCallerIdentity().arn());

        String token = identities.getOpenIdToken(r -> r.identityId(identity)).token();
        assertEquals(role.arn(), account.client(IamClient.builder(), exchange(role, token).credentials())
                .getRole(r -> r.roleName(role.roleName())).role().arn());
        for (AwsCredentials wrong : List.of(
                AwsSessionCredentials.create(guest.accessKeyId(), guest.secretKey(), "wrong"),
                AwsBasicCredentials.create(guest.accessKeyId(), guest.secretKey()))) {
            assertEquals(403, assertThrows(StsException.class,
                    () -> account.client(StsClient.builder(), wrong).getCallerIdentity()).statusCode());
        }
        account.setTrust(role, IamTestPolicies.deny(trust(pool)));
        assertAwsError("InvalidIdentityPoolConfigurationException", 400,
                () -> identities.getCredentialsForIdentity(r -> r.identityId(identity)));
        assertAwsError("AccessDenied", 403, () -> exchange(role, token));
    }

    @Test
    void scopedDeveloperManagementAndTheIssuersHostNameLeadToAuthenticatedRealRoleSession() {
        String pool = pool();
        String otherPool = pool();
        Role role = role(pool, "authenticated");
        account.setPolicy(role, IamTestPolicies.allow("\"iam:GetRole\"", role.arn()));
        CognitoIdentityClient manager = account.userClient(CognitoIdentityClient.builder(), IamTestPolicies.allow(
                "[\"cognito-identity:GetOpenIdTokenForDeveloperIdentity\","
                        + "\"cognito-identity:LookupDeveloperIdentity\"]",
                "arn:aws:cognito-identity:us-east-1:" + account.id() + ":identitypool/" + pool));
        GetOpenIdTokenForDeveloperIdentityResponse developer = developer(manager, pool, "alice");
        assertEquals(developer.identityId(), manager.lookupDeveloperIdentity(r -> r.identityPoolId(pool)
                .developerUserIdentifier("alice").maxResults(1)).identityId());
        assertThrows(CognitoIdentityException.class, () -> developer(manager, otherPool, "alice"));
        assertEquals(List.of(),
                identities.listIdentities(r -> r.identityPoolId(otherPool).maxResults(60)).identities());

        String token = developer.token();
        assertEquals(role.arn(), roleArn(role, session(authenticated(developer))));
        assertAwsError("NotAuthorizedException", 400,
                () -> authenticated(developer, issuerOf(token), token));
        assertAwsError("NotAuthorizedException", 400,
                () -> authenticated(developer, PRINCIPAL, token.substring(0, token.lastIndexOf('.') + 1)));
        assertEquals("arn:aws:sts::" + account.id() + ":assumed-role/" + role.roleName() + "/web",
                exchange(role, token).assumedRoleUser().arn());
        account.setTrust(role, IamTestPolicies.deny(trust(pool)));
        assertAwsError("InvalidIdentityPoolConfigurationException", 400, () -> authenticated(developer));
        assertThrows(StsException.class, () -> exchange(role, token));
    }

    @Test
    void classicExchangeRechecksThePoolsSetting() {
        String pool = pool();
        Role role = account.role(trust(pool), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        String guest = identities.getId(r -> r.identityPoolId(pool)).identityId();
        String token = identities.getOpenIdToken(r -> r.identityId(guest)).token();
        exchange(role, token);
        allowClassicFlow(pool, false);
        assertNotEligible(role, token, guest, "The identity is not eligible for classic authentication.");
        allowClassicFlow(pool, true);
        exchange(role, token);
        identities.deleteIdentities(r -> r.identityIdsToDelete(guest));
        assertNotEligible(role, token, guest, "The token's identity is not there any more.");
    }

    // Catches: a token of before refused once its identity lost the login. AWS's evaluation suite records that STS and
    // GetCredentialsForIdentity take it: cognito-identity, disabled-identity-unlink-orphan-login-calls-rejected ("it
    // removes the mapping, not already-issued tokens").
    @Test
    void aTokenOfBeforeTheUnlinkGetsTheRoleInBothFlows() {
        String pool = pool();
        Role role = role(pool, "authenticated");
        GetOpenIdTokenForDeveloperIdentityResponse developer = developer(identities, pool, "alice");
        exchange(role, developer.token());
        authenticated(developer);

        identities.unlinkDeveloperIdentity(r -> r.identityPoolId(pool).identityId(developer.identityId())
                .developerProviderName(PROVIDER).developerUserIdentifier("alice"));
        assertEquals(developer.identityId(), exchange(role, developer.token()).subjectFromWebIdentityToken());
        authenticated(developer);

        account.setTrust(role, IamTestPolicies.deny(trust(pool)));
        assertNotAuthorized(role, developer.token());
        assertAwsError("InvalidIdentityPoolConfigurationException", 400, () -> authenticated(developer));
    }

    // Catches: a guest's token of before refused at STS once its pool is deleted. AWS's evaluation suite records that
    // STS takes it: cognito-identity, iam and sts, deleted-pool-mints-nothing-new-yet-an-earlier-token-still-assumes-
    // its-role. And: a deleted pool that still gives out tokens or credentials, or whose developer's token is taken.
    @Test
    void aGuestsTokenOfADeletedPoolAssumesTheRoleAtStsWhileItsTrustPolicyAllows() {
        String pool = pool();
        Role role = role(pool, "unauthenticated");
        String guest = identities.getId(r -> r.identityPoolId(pool)).identityId();
        String token = identities.getOpenIdToken(r -> r.identityId(guest)).token();
        String developers = developer(identities, pool, "alice").token();
        identities.getCredentialsForIdentity(r -> r.identityId(guest));

        identities.deleteIdentityPool(r -> r.identityPoolId(pool));
        AssumeRoleWithWebIdentityResponse after = exchange(role, token);
        assertEquals(guest, after.subjectFromWebIdentityToken());
        assertEquals(pool, after.audience());
        assertAwsError("ResourceNotFoundException", 400, () -> identities.getOpenIdToken(r -> r.identityId(guest)));
        assertAwsError("ResourceNotFoundException", 400,
                () -> identities.getCredentialsForIdentity(r -> r.identityId(guest)));
        assertAwsError("InvalidIdentityToken", 400, NO_KEY, () -> exchange(role, developers));

        account.setTrust(role, IamTestPolicies.deny(trust(pool)));
        assertNotAuthorized(role, token);
    }

    // Catches: a developer's token taken only from a pool that has turned the basic flow on, which AWS doesn't ask;
    // and the refusals of a pool's token in other words than STS has for them.
    @Test
    void aDevelopersTokenIsTakenByTheTrustPolicyAloneAndRefusedInTheWordsOfSts() {
        String pool = poolWithoutTheBasicFlow();
        Role role = account.role(trust(pool), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        GetOpenIdTokenForDeveloperIdentityResponse developer = developer(identities, pool, "alice");
        String token = developer.token();
        AssumeRoleWithWebIdentityResponse response = exchange(role, token, 3600);
        assertEquals(developer.identityId(), response.subjectFromWebIdentityToken());
        assertEquals(pool, response.audience());
        assertEquals(PRINCIPAL, response.provider());

        assertAwsError("ValidationError", 400,
                "The requested DurationSeconds exceeds the MaxSessionDuration set for this role.",
                () -> exchange(role, token, 3601));
        String other = developer(identities, poolWithoutTheBasicFlow(), "bob").token();
        assertNotAuthorized(role, other);
        assertNotAuthorized(role, identities.getOpenIdTokenForDeveloperIdentity(r -> r.identityPoolId(pool)
                .logins(Map.of(PROVIDER, "carol")).principalTags(Map.of("team", "blue"))).token());

        String[] parts = token.split("\\.");
        assertAwsError("InvalidIdentityToken", 400, "The web identity token provided could not be validated."
                        + " See the AssumeRoleWithWebIdentity documentation for requirements.",
                () -> exchange(role, parts[0] + "." + other.split("\\.")[1] + "." + parts[2]));
        assertAwsError("InvalidIdentityToken", 400, NO_KEY, () -> exchange(role,
                encoded("{\"alg\":\"RS512\",\"kid\":\"unknown\"}") + "." + parts[1] + "." + parts[2]));
        assertAwsError("InvalidIdentityToken", 400, "We don't accept unsigned JWTs",
                () -> exchange(role, encoded("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + parts[1] + "."));
    }

    // Catches: the basic flow's trust policy read without the application's connection, or the enhanced flow's with it.
    @Test
    void onlyTheBasicFlowsTrustPolicyReadsTheClientsConnection() {
        String pool = pool();
        Role role = role(pool, "unauthenticated");
        String identity = identities.getId(r -> r.identityPoolId(pool)).identityId();
        String token = identities.getOpenIdToken(r -> r.identityId(identity)).token();
        exchange(role, token);
        for (String denied : List.of("\"Bool\":{\"aws:SecureTransport\":\"false\"}",
                "\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.0/8\",\"::1/128\"]}",
                "\"StringLike\":{\"aws:UserAgent\":\"aws-sdk-java/*\"}")) {
            account.setTrust(role, trustDenying(pool, denied));
            assertNotAuthorized(role, token);
            identities.getCredentialsForIdentity(r -> r.identityId(identity));
        }
        // What AWS documents of the request Cognito makes itself.
        for (String denied : List.of("\"Bool\":{\"aws:SecureTransport\":\"true\"}",
                "\"StringEquals\":{\"aws:RequestedRegion\":\"us-east-1\"}",
                "\"StringEquals\":{\"aws:ResourceAccount\":\"" + account.id() + "\"}",
                "\"DateGreaterThan\":{\"aws:CurrentTime\":\"2020-01-01T00:00:00Z\"}",
                "\"Bool\":{\"aws:ViaAWSService\":\"false\"}",
                "\"StringEquals\":{\"aws:FederatedProvider\":\"" + PRINCIPAL + "\"}")) {
            account.setTrust(role, trustDenying(pool, denied));
            assertAwsError("InvalidIdentityPoolConfigurationException", 400,
                    () -> identities.getCredentialsForIdentity(r -> r.identityId(identity)));
        }
        account.setTrust(role, trustDenying(pool, "\"Null\":{\"aws:PrincipalIsAWSService\":\"false\"}"));
        identities.getCredentialsForIdentity(r -> r.identityId(identity));
    }

    // Catches: a developer identity's token, whose iss claim is a URL, read in a trust policy with the URL's scheme, so
    // that a Deny naming its issuer as AWS writes it misses it.
    @Test
    void aDeveloperIdentitysTokenGivesItsIssuerWithoutTheScheme() {
        String pool = pool();
        Role role = role(pool, "authenticated");
        account.setTrust(role, trustDenying(pool, issuerCondition("StringNotLike")));
        GetOpenIdTokenForDeveloperIdentityResponse developer = developer(identities, pool, "alice");
        exchange(role, developer.token());
        authenticated(developer);

        account.setTrust(role, trustDenying(pool, issuerCondition("StringLike")));
        assertNotAuthorized(role, developer.token());
        assertThrows(CognitoIdentityException.class, () -> authenticated(developer));
    }

    /** STS answers such a token in its own words; the log says what the identity lacks. */
    private void assertNotEligible(Role role, String token, String identity, String reason) {
        List<String> logged = LogCapture.formattedContaining(StsQueryHandler.class, role.arn(), () -> {
            assertNotAuthorized(role, token);
            return null;
        });
        assertEquals(List.of("STS DENY: caller=" + issuerOf(token) + " subject=" + identity
                + " action=sts:AssumeRoleWithWebIdentity role=" + role.arn() + ", " + reason), logged);
    }

    private void assertNotAuthorized(Role role, String token) {
        assertAwsError("AccessDenied", 403, NOT_AUTHORIZED, () -> exchange(role, token));
    }

    private String serviceAccountToken(String issuer, String name) {
        return RequestScopes.callAs(account.id(),
                () -> oidc.mintServiceAccountToken("cluster", issuer, "default", name, "sts.amazonaws.com", 3600));
    }

    private static String encoded(String header) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(header.getBytes(StandardCharsets.UTF_8));
    }

    /** The {@code iss} claim of a token, as Floci's log names who presented it. */
    private static String issuerOf(String token) {
        return new ObjectMapper().readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1])).path("iss").asString();
    }

    private static String issuerCondition(String operator) {
        return "\"" + operator + "\":{\"aws:OriginIdentity/Issuer\":\"" + PRINCIPAL + "\"}";
    }

    private static GetOpenIdTokenForDeveloperIdentityResponse developer(CognitoIdentityClient caller, String pool,
                                                                        String user) {
        return caller.getOpenIdTokenForDeveloperIdentity(r -> r.identityPoolId(pool).logins(Map.of(PROVIDER, user)));
    }

    /** The enhanced flow's credentials for a developer identity's token. */
    private Credentials authenticated(GetOpenIdTokenForDeveloperIdentityResponse developer) {
        return authenticated(developer, PRINCIPAL, developer.token());
    }

    private Credentials authenticated(GetOpenIdTokenForDeveloperIdentityResponse developer, String login,
                                      String token) {
        return identities.getCredentialsForIdentity(r -> r.identityId(developer.identityId())
                .logins(Map.of(login, token))).credentials();
    }

    private static AwsCredentials session(Credentials issued) {
        return AwsSessionCredentials.create(issued.accessKeyId(), issued.secretKey(), issued.sessionToken());
    }

    /** The role's ARN, as the caller with {@code credentials} reads it. */
    private String roleArn(Role role, AwsCredentials credentials) {
        return account.client(IamClient.builder(), credentials).getRole(r -> r.roleName(role.roleName())).role().arn();
    }

    private AssumeRoleWithWebIdentityResponse exchange(Role role, String token) {
        return exchange(role, token, null);
    }

    private AssumeRoleWithWebIdentityResponse exchange(Role role, String token, Integer duration) {
        return sts.assumeRoleWithWebIdentity(r -> r.roleArn(role.arn()).roleSessionName("web")
                .durationSeconds(duration).webIdentityToken(token));
    }

    /** The role {@code pool} gives its {@code kind} of identities. */
    private Role role(String pool, String kind) {
        Role role = account.role(trust(pool), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        identities.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of(kind, role.arn())));
        return role;
    }

    private static String federated(String trust) {
        return trust.replace("{\"AWS\":", "{\"Federated\":");
    }

    /** A trust policy allowing the pool's identities the role, but not where {@code denied}, an operator, holds. */
    private static String trustDenying(String pool, String denied) {
        String audience = "{\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\"" + pool + "\"}";
        return federated(IamTestPolicies.both(IamTestPolicies.trustIf(audience + "}", PRINCIPAL, ASSUME),
                IamTestPolicies.deny(IamTestPolicies.trustIf(audience + "," + denied + "}", PRINCIPAL, ASSUME))));
    }

    private static String trust(String pool) {
        return federated(IamTestPolicies.trustIf("{\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\"" + pool + "\"},"
                + "\"ForAnyValue:StringEquals\":{\"" + PRINCIPAL
                + ":amr\":[\"authenticated\",\"unauthenticated\"]}}", PRINCIPAL, ASSUME));
    }

    private String pool() {
        return identities.createIdentityPool(r -> r.identityPoolName("pool").allowUnauthenticatedIdentities(true)
                .allowClassicFlow(true).developerProviderName(PROVIDER)).identityPoolId();
    }

    private String poolWithoutTheBasicFlow() {
        return identities.createIdentityPool(r -> r.identityPoolName("pool").allowUnauthenticatedIdentities(false)
                .developerProviderName(PROVIDER)).identityPoolId();
    }

    private void allowClassicFlow(String pool, boolean allowed) {
        identities.updateIdentityPool(r -> r.identityPoolId(pool).identityPoolName("pool")
                .allowUnauthenticatedIdentities(true).allowClassicFlow(allowed).developerProviderName(PROVIDER));
    }
}
