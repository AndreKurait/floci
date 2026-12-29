package io.floci.aws.services.cognitoidentity;

import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.StsQueryHandler;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cognitoidentity.CognitoIdentityClient;
import software.amazon.awssdk.services.cognitoidentity.model.CognitoIdentityException;
import software.amazon.awssdk.services.cognitoidentity.model.Credentials;
import software.amazon.awssdk.services.cognitoidentity.model.GetOpenIdTokenForDeveloperIdentityResponse;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleWithWebIdentityResponse;
import software.amazon.awssdk.services.sts.model.StsException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class CognitoIdentityCredentialsIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final String PRINCIPAL = "cognito-identity.amazonaws.com";
    private static final String PROVIDER = "login.example.test";
    private static final String NOT_AUTHORIZED = "Not authorized to perform sts:AssumeRoleWithWebIdentity";
    private static final AwsCredentialsProvider ROOT = StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));
    @TestHTTPResource URI endpoint;
    @Inject IamService iamService;
    @Inject EksOidcService oidc;

    @Test
    void mixedTrustRoutesOtherOidcTokensThroughSignatureAndTrustVerification() {
        String name = "mixed-oidc-" + UUID.randomUUID();
        String issuer = oidc.newIssuerUrl("us-east-1");
        String issuerKey = issuer.substring(8);
        String providerArn = "arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + issuerKey;
        String policy = "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\""
                + PRINCIPAL + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\"},"
                + "{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\"" + providerArn
                + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":{\"StringEquals\":{\""
                + issuerKey + ":sub\":\"system:serviceaccount:default:app\"}}}]}";
        List<String> sessions = new ArrayList<>();
        try (IamClient admin = iam(ROOT); StsClient sts = sts(AnonymousCredentialsProvider.create())) {
            String roleArn = admin.createRole(r -> r.roleName(name).assumeRolePolicyDocument(policy)).role().arn();
            try {
                String token = oidc.mintServiceAccountToken(name, issuer, "default", "app", "sts.amazonaws.com", 3600);
                AssumeRoleWithWebIdentityResponse response = sts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                        .roleSessionName("mixed").webIdentityToken(token));
                sessions.add(response.credentials().accessKeyId());
                assertEquals(issuer, response.provider());
                assertEquals("system:serviceaccount:default:app", response.subjectFromWebIdentityToken());
                String[] parts = token.split("\\.");
                String damaged = parts[0] + "." + parts[1] + ".invalid";
                StsException invalid = assertThrows(StsException.class, () -> recordMixedSession(sts, roleArn, damaged, sessions));
                assertEquals("InvalidIdentityToken", invalid.awsErrorDetails().errorCode());
                String denied = oidc.mintServiceAccountToken(name, issuer, "default", "other", "sts.amazonaws.com", 3600);
                StsException untrusted = assertThrows(StsException.class, () -> recordMixedSession(sts, roleArn, denied, sessions));
                assertEquals("AccessDenied", untrusted.awsErrorDetails().errorCode());
                StsException opaque = assertThrows(StsException.class,
                        () -> recordMixedSession(sts, roleArn, "stripped-of-all-jwt-fields", sessions));
                assertEquals("InvalidIdentityToken", opaque.awsErrorDetails().errorCode());
            } finally {
                for (String accessKey : sessions) {
                    iamService.unregisterSession(ACCOUNT, accessKey);
                    assertTrue(iamService.resolveCallerArns(accessKey).isEmpty());
                }
                oidc.deleteKey(name);
                assertTrue(oidc.findKeyByCluster(name).isEmpty());
                admin.deleteRole(r -> r.roleName(name));
            }
        }
    }

    private void recordMixedSession(StsClient sts, String roleArn, String token, List<String> sessions) {
        AssumeRoleWithWebIdentityResponse response = sts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                .roleSessionName("mixed-check").webIdentityToken(token));
        sessions.add(response.credentials().accessKeyId());
    }

    @Test
    void guestScopeDownClassicPermissionsSessionTokenAndTrustDenyAreEnforcedOnSignedRequests() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-guest-" + suffix;
        String bucket = "cognito-guest-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT);
             CognitoIdentityClient publicClient = identities(AnonymousCredentialsProvider.create());
             IamClient iam = iam(ROOT); S3Client rootS3 = s3(ROOT);
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = pool(admin, suffix);
            String roleArn = null;
            try {
                roleArn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trust(pool, "Allow"))).role().arn();
                String exactRoleArn = roleArn;
                iam.putRolePolicy(r -> r.roleName(roleName).policyName("data").policyDocument(
                        "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::"
                        + bucket + "/allowed\",\"Condition\":{\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\"" + pool
                        + "\"},\"ForAnyValue:StringEquals\":{\"" + PRINCIPAL + ":amr\":\"unauthenticated\"}}},"
                        // Catches: a pool identity's session whose requests do not carry the provider it came from.
                        + "{\"Effect\":\"Allow\",\"Action\":\"iam:GetRole\",\"Resource\":\"" + exactRoleArn
                        + "\",\"Condition\":{\"StringEquals\":{\"aws:FederatedProvider\":\"" + PRINCIPAL + "\"}}}]}"));
                admin.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("unauthenticated", exactRoleArn)));
                rootS3.createBucket(r -> r.bucket(bucket));
                rootS3.putObject(r -> r.bucket(bucket).key("allowed"), RequestBody.fromString("allowed-content"));
                rootS3.putObject(r -> r.bucket(bucket).key("denied"), RequestBody.fromString("private-content"));
                String identity = publicClient.getId(r -> r.identityPoolId(pool)).identityId();
                Credentials guest = publicClient.getCredentialsForIdentity(r -> r.identityId(identity)).credentials();
                sessions.add(guest.accessKeyId());
                AwsCredentialsProvider guestProvider = session(guest.accessKeyId(), guest.secretKey(), guest.sessionToken());
                try (S3Client guestS3 = s3(guestProvider); IamClient guestIam = iam(guestProvider);
                     StsClient guestSts = sts(guestProvider)) {
                    assertEquals("allowed-content", guestS3.getObjectAsBytes(r -> r.bucket(bucket).key("allowed")).asUtf8String());
                    assertEquals(403, assertThrows(S3Exception.class,
                            () -> guestS3.getObjectAsBytes(r -> r.bucket(bucket).key("denied"))).statusCode());
                    assertEquals(403, assertThrows(IamException.class,
                            () -> guestIam.getRole(r -> r.roleName(roleName))).statusCode());
                    assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName + "/CognitoIdentityCredentials",
                            guestSts.getCallerIdentity().arn());
                }
                String token = publicClient.getOpenIdToken(r -> r.identityId(identity)).token();
                AssumeRoleWithWebIdentityResponse classic = anonymousSts.assumeRoleWithWebIdentity(r ->
                        r.roleArn(exactRoleArn).roleSessionName("classic").webIdentityToken(token));
                sessions.add(classic.credentials().accessKeyId());
                try (IamClient classicIam = iam(session(classic.credentials().accessKeyId(),
                        classic.credentials().secretAccessKey(), classic.credentials().sessionToken()))) {
                    assertEquals(exactRoleArn, classicIam.getRole(r -> r.roleName(roleName)).role().arn());
                }
                try (StsClient wrongToken = sts(session(guest.accessKeyId(), guest.secretKey(), "wrong"));
                     StsClient missingToken = sts(StaticCredentialsProvider.create(
                             AwsBasicCredentials.create(guest.accessKeyId(), guest.secretKey())))) {
                    assertEquals(403, assertThrows(StsException.class, wrongToken::getCallerIdentity).statusCode());
                    assertEquals(403, assertThrows(StsException.class, missingToken::getCallerIdentity).statusCode());
                }
                iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(trust(pool, "Deny")));
                assertEquals("InvalidIdentityPoolConfigurationException", assertThrows(CognitoIdentityException.class,
                        () -> publicClient.getCredentialsForIdentity(r -> r.identityId(identity))).awsErrorDetails().errorCode());
                assertEquals("AccessDenied", assertThrows(StsException.class, () -> anonymousSts.assumeRoleWithWebIdentity(r ->
                        r.roleArn(exactRoleArn).roleSessionName("denied").webIdentityToken(token))).awsErrorDetails().errorCode());
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                rootS3.deleteObject(r -> r.bucket(bucket).key("allowed"));
                rootS3.deleteObject(r -> r.bucket(bucket).key("denied"));
                rootS3.deleteBucket(r -> r.bucket(bucket));
                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                if (roleArn != null) {
                    iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("data"));
                    iam.deleteRole(r -> r.roleName(roleName));
                }
            }
        }
    }

    @Test
    void scopedDeveloperManagementAndExactIssuedIssuerLeadToAuthenticatedRealRoleSession() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-dev-" + suffix;
        String userName = "cognito-manager-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT); IamClient iam = iam(ROOT);
             CognitoIdentityClient publicClient = identities(AnonymousCredentialsProvider.create());
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = pool(admin, suffix);
            String otherPool = pool(admin, suffix + "other");
            String accessKeyId = null;
            try {
                String roleArn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trust(pool, "Allow"))).role().arn();
                iam.putRolePolicy(r -> r.roleName(roleName).policyName("data").policyDocument(
                        "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"iam:GetRole\",\"Resource\":\"" + roleArn + "\"}}"));
                admin.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("authenticated", roleArn)));
                iam.createUser(r -> r.userName(userName));
                iam.putUserPolicy(r -> r.userName(userName).policyName("manage").policyDocument(
                        "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":[\"cognito-identity:GetOpenIdTokenForDeveloperIdentity\","
                        + "\"cognito-identity:LookupDeveloperIdentity\"],\"Resource\":\"arn:aws:cognito-identity:us-east-1:"
                        + ACCOUNT + ":identitypool/" + pool + "\"}}"));
                AccessKey userKey = iam.createAccessKey(r -> r.userName(userName)).accessKey();
                accessKeyId = userKey.accessKeyId();
                GetOpenIdTokenForDeveloperIdentityResponse developer;
                try (CognitoIdentityClient manager = identities(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(userKey.accessKeyId(), userKey.secretAccessKey())))) {
                    developer = manager.getOpenIdTokenForDeveloperIdentity(r -> r.identityPoolId(pool)
                            .logins(Map.of(PROVIDER, "alice")));
                    assertEquals(developer.identityId(), manager.lookupDeveloperIdentity(r -> r.identityPoolId(pool)
                            .developerUserIdentifier("alice")).identityId());
                    assertThrows(CognitoIdentityException.class, () -> manager.getOpenIdTokenForDeveloperIdentity(r ->
                            r.identityPoolId(otherPool).logins(Map.of(PROVIDER, "alice"))));
                    assertTrue(admin.listIdentities(r -> r.identityPoolId(otherPool).maxResults(60)).identities().isEmpty());
                }
                String issuer = new ObjectMapper().readTree(Base64.getUrlDecoder().decode(developer.token().split("\\.")[1]))
                        .path("iss").asString();
                Credentials enhanced = publicClient.getCredentialsForIdentity(r -> r.identityId(developer.identityId())
                        .logins(Map.of(issuer, developer.token()))).credentials();
                sessions.add(enhanced.accessKeyId());
                try (IamClient assumed = iam(session(enhanced.accessKeyId(), enhanced.secretKey(), enhanced.sessionToken()))) {
                    assertEquals(roleArn, assumed.getRole(r -> r.roleName(roleName)).role().arn());
                }
                assertThrows(CognitoIdentityException.class, () -> publicClient.getCredentialsForIdentity(r ->
                        r.identityId(developer.identityId()).logins(Map.of("https://" + issuer, developer.token()))));
                String unsigned = developer.token().substring(0, developer.token().lastIndexOf('.') + 1);
                assertThrows(CognitoIdentityException.class, () -> publicClient.getCredentialsForIdentity(r ->
                        r.identityId(developer.identityId()).logins(Map.of(issuer, unsigned))));
                AssumeRoleWithWebIdentityResponse classic = anonymousSts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                        .roleSessionName("developer").webIdentityToken(developer.token()));
                sessions.add(classic.credentials().accessKeyId());
                assertEquals("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName + "/developer", classic.assumedRoleUser().arn());
                iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(trust(pool, "Deny")));
                assertThrows(CognitoIdentityException.class, () -> publicClient.getCredentialsForIdentity(r ->
                        r.identityId(developer.identityId()).logins(Map.of(issuer, developer.token()))));
                assertThrows(StsException.class, () -> anonymousSts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                        .roleSessionName("denied").webIdentityToken(developer.token())));
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                admin.deleteIdentityPool(r -> r.identityPoolId(otherPool));
                if (accessKeyId != null) {
                    String key = accessKeyId;
                    iam.deleteAccessKey(r -> r.userName(userName).accessKeyId(key));
                    iam.deleteUserPolicy(r -> r.userName(userName).policyName("manage"));
                    iam.deleteUser(r -> r.userName(userName));
                }
                iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("data"));
                iam.deleteRole(r -> r.roleName(roleName));
            }
        }
    }

    @Test
    void classicExchangeRechecksThePoolsSetting() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-classic-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT); IamClient iam = iam(ROOT);
             CognitoIdentityClient publicClient = identities(AnonymousCredentialsProvider.create());
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = pool(admin, suffix);
            String createdRoleArn = null;
            try {
                createdRoleArn = iam.createRole(r -> r.roleName(roleName)
                        .assumeRolePolicyDocument(trust(pool, "Allow"))).role().arn();
                String roleArn = createdRoleArn;
                String guest = publicClient.getId(r -> r.identityPoolId(pool)).identityId();
                String token = publicClient.getOpenIdToken(r -> r.identityId(guest)).token();
                exchange(anonymousSts, roleArn, token, sessions);

                admin.updateIdentityPool(r -> r.identityPoolId(pool).identityPoolName("iam-" + suffix)
                        .allowUnauthenticatedIdentities(true).allowClassicFlow(false).developerProviderName(PROVIDER));
                assertNotEligible(anonymousSts, roleArn, token, guest,
                        "The identity is not eligible for classic authentication.", sessions);

                admin.updateIdentityPool(r -> r.identityPoolId(pool).identityPoolName("iam-" + suffix)
                        .allowUnauthenticatedIdentities(true).allowClassicFlow(true).developerProviderName(PROVIDER));
                exchange(anonymousSts, roleArn, token, sessions);

                admin.deleteIdentities(r -> r.identityIdsToDelete(guest));
                assertNotEligible(anonymousSts, roleArn, token, guest, "The token's identity is not there any more.",
                        sessions);
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                if (createdRoleArn != null) {
                    iam.deleteRole(r -> r.roleName(roleName));
                }
            }
        }
    }

    // Catches: a token of before refused at STS once its identity lost the login. AWS's evaluation suite records that
    // STS takes it: cognito-identity, disabled-identity-unlink-orphan-login-calls-rejected ("it removes the mapping,
    // not already-issued tokens"). GetCredentialsForIdentity still asks what the identity is now.
    @Test
    void aTokenOfBeforeTheUnlinkAssumesTheRoleAtStsAndGetsNoCredentialsOfThePool() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-unlinked-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT); IamClient iam = iam(ROOT);
             CognitoIdentityClient publicClient = identities(AnonymousCredentialsProvider.create());
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = pool(admin, suffix);
            String createdRoleArn = null;
            try {
                createdRoleArn = iam.createRole(r -> r.roleName(roleName)
                        .assumeRolePolicyDocument(trust(pool, "Allow"))).role().arn();
                String roleArn = createdRoleArn;
                admin.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("authenticated", roleArn)));
                GetOpenIdTokenForDeveloperIdentityResponse developer = admin.getOpenIdTokenForDeveloperIdentity(r ->
                        r.identityPoolId(pool).logins(Map.of(PROVIDER, "alice")));
                String token = developer.token();
                exchange(anonymousSts, roleArn, token, sessions);
                sessions.add(authenticated(publicClient, developer).accessKeyId());

                admin.unlinkDeveloperIdentity(r -> r.identityPoolId(pool).identityId(developer.identityId())
                        .developerProviderName(PROVIDER).developerUserIdentifier("alice"));
                AssumeRoleWithWebIdentityResponse after = anonymousSts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                        .roleSessionName("unlinked").webIdentityToken(token));
                sessions.add(after.credentials().accessKeyId());
                assertEquals(developer.identityId(), after.subjectFromWebIdentityToken());
                assertEquals("NotAuthorizedException", assertThrows(CognitoIdentityException.class,
                        () -> authenticated(publicClient, developer)).awsErrorDetails().errorCode());

                iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(trust(pool, "Deny")));
                assertAwsError("AccessDenied", 403, NOT_AUTHORIZED,
                        () -> exchange(anonymousSts, roleArn, token, sessions));
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                if (createdRoleArn != null) {
                    iam.deleteRole(r -> r.roleName(roleName));
                }
            }
        }
    }

    // Catches: a guest's token of before refused at STS once its pool is deleted. AWS's evaluation suite records that
    // STS takes it: cognito-identity, iam and sts, deleted-pool-mints-nothing-new-yet-an-earlier-token-still-assumes-
    // its-role. And: a deleted pool that still gives out tokens or credentials, or whose developer's token is taken.
    @Test
    void aGuestsTokenOfADeletedPoolAssumesTheRoleAtStsWhileItsTrustPolicyAllows() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-deleted-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT); IamClient iam = iam(ROOT);
             CognitoIdentityClient publicClient = identities(AnonymousCredentialsProvider.create());
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = pool(admin, suffix);
            String createdRoleArn = null;
            boolean deleted = false;
            try {
                createdRoleArn = iam.createRole(r -> r.roleName(roleName)
                        .assumeRolePolicyDocument(trust(pool, "Allow"))).role().arn();
                String roleArn = createdRoleArn;
                admin.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("unauthenticated", roleArn)));
                String guest = publicClient.getId(r -> r.identityPoolId(pool)).identityId();
                String token = publicClient.getOpenIdToken(r -> r.identityId(guest)).token();
                String developers = admin.getOpenIdTokenForDeveloperIdentity(r -> r.identityPoolId(pool)
                        .logins(Map.of(PROVIDER, "alice"))).token();
                sessions.add(publicClient.getCredentialsForIdentity(r -> r.identityId(guest)).credentials()
                        .accessKeyId());

                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                deleted = true;
                AssumeRoleWithWebIdentityResponse after = anonymousSts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                        .roleSessionName("after-delete").webIdentityToken(token));
                sessions.add(after.credentials().accessKeyId());
                assertEquals(guest, after.subjectFromWebIdentityToken());
                assertEquals(pool, after.audience());
                for (Executable gone : List.<Executable>of(
                        () -> publicClient.getOpenIdToken(r -> r.identityId(guest)),
                        () -> publicClient.getCredentialsForIdentity(r -> r.identityId(guest)))) {
                    assertEquals("ResourceNotFoundException", assertThrows(CognitoIdentityException.class, gone)
                            .awsErrorDetails().errorCode());
                }
                assertAwsError("InvalidIdentityToken", 400, "Couldn't retrieve verification key from your identity"
                                + " provider, please reference AssumeRoleWithWebIdentity documentation for"
                                + " requirements",
                        () -> exchange(anonymousSts, roleArn, developers, sessions));

                iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(trust(pool, "Deny")));
                assertAwsError("AccessDenied", 403, NOT_AUTHORIZED,
                        () -> exchange(anonymousSts, roleArn, token, sessions));
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                if (!deleted) {
                    admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                }
                if (createdRoleArn != null) {
                    iam.deleteRole(r -> r.roleName(roleName));
                }
            }
        }
    }

    /** STS answers such a token in its own words; the log says what the identity lacks. */
    private void assertNotEligible(StsClient sts, String roleArn, String token, String identity, String reason,
                                   List<String> sessions) {
        List<String> logged = LogCapture.formattedContaining(StsQueryHandler.class, roleArn, () -> {
            return assertAwsError("AccessDenied", 403, NOT_AUTHORIZED,
                    () -> exchange(sts, roleArn, token, sessions));
        });
        assertEquals(List.of("STS DENY: caller=" + issuerOf(token) + " subject=" + identity
                + " action=sts:AssumeRoleWithWebIdentity role=" + roleArn + ", " + reason), logged);
    }

    // Catches: a developer's token taken only from a pool that has turned the basic flow on, which AWS doesn't ask;
    // and the refusals of a pool's token in other words than STS has for them.
    @Test
    void aDevelopersTokenIsTakenByTheTrustPolicyAloneAndRefusedInTheWordsOfSts() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-developer-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT); IamClient iam = iam(ROOT);
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = poolWithoutTheBasicFlow(admin, suffix);
            String otherPool = poolWithoutTheBasicFlow(admin, suffix + "other");
            String createdRoleArn = null;
            try {
                String roleArn = iam.createRole(r -> r.roleName(roleName)
                        .assumeRolePolicyDocument(trust(pool, "Allow"))).role().arn();
                createdRoleArn = roleArn;
                GetOpenIdTokenForDeveloperIdentityResponse developer = admin.getOpenIdTokenForDeveloperIdentity(r ->
                        r.identityPoolId(pool).logins(Map.of(PROVIDER, "alice")));
                String token = developer.token();

                AssumeRoleWithWebIdentityResponse response = anonymousSts.assumeRoleWithWebIdentity(r ->
                        r.roleArn(roleArn).roleSessionName("developer").durationSeconds(3600).webIdentityToken(token));
                sessions.add(response.credentials().accessKeyId());
                assertEquals(developer.identityId(), response.subjectFromWebIdentityToken());
                assertEquals(pool, response.audience());
                assertEquals(PRINCIPAL, response.provider());

                assertAwsError("ValidationError", 400,
                        "The requested DurationSeconds exceeds the MaxSessionDuration set for this role.",
                        () -> anonymousSts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                                .roleSessionName("developer").durationSeconds(3601).webIdentityToken(token)));
                String other = admin.getOpenIdTokenForDeveloperIdentity(r -> r.identityPoolId(otherPool)
                        .logins(Map.of(PROVIDER, "bob"))).token();
                assertAwsError("AccessDenied", 403, NOT_AUTHORIZED,
                        () -> exchange(anonymousSts, roleArn, other, sessions));
                String tagged = admin.getOpenIdTokenForDeveloperIdentity(r -> r.identityPoolId(pool)
                        .logins(Map.of(PROVIDER, "carol")).principalTags(Map.of("team", "blue"))).token();
                assertAwsError("AccessDenied", 403, NOT_AUTHORIZED,
                        () -> exchange(anonymousSts, roleArn, tagged, sessions));

                String[] parts = token.split("\\.");
                String[] otherParts = other.split("\\.");
                assertAwsError("InvalidIdentityToken", 400, "The web identity token provided could not be validated."
                                + " See the AssumeRoleWithWebIdentity documentation for requirements.",
                        () -> exchange(anonymousSts, roleArn, parts[0] + "." + otherParts[1] + "." + parts[2],
                                sessions));
                assertAwsError("InvalidIdentityToken", 400, "Couldn't retrieve verification key from your identity"
                                + " provider, please reference AssumeRoleWithWebIdentity documentation for"
                                + " requirements",
                        () -> exchange(anonymousSts, roleArn, encoded("{\"alg\":\"RS512\",\"kid\":\"unknown\"}") + "."
                                + parts[1] + "." + parts[2], sessions));
                assertAwsError("InvalidIdentityToken", 400, "We don't accept unsigned JWTs",
                        () -> exchange(anonymousSts, roleArn, encoded("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "."
                                + parts[1] + ".", sessions));
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                admin.deleteIdentityPool(r -> r.identityPoolId(otherPool));
                if (createdRoleArn != null) {
                    iam.deleteRole(r -> r.roleName(roleName));
                }
            }
        }
    }

    // Catches: the basic flow's trust policy read without the application's connection, or the enhanced flow's with it.
    @Test
    void onlyTheBasicFlowsTrustPolicyReadsTheClientsConnection() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-connection-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT); IamClient iam = iam(ROOT);
             CognitoIdentityClient publicClient = identities(AnonymousCredentialsProvider.create());
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = pool(admin, suffix);
            String createdRoleArn = null;
            try {
                String roleArn = iam.createRole(r -> r.roleName(roleName)
                        .assumeRolePolicyDocument(trust(pool, "Allow"))).role().arn();
                createdRoleArn = roleArn;
                admin.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("unauthenticated", roleArn)));
                String identity = publicClient.getId(r -> r.identityPoolId(pool)).identityId();
                String token = publicClient.getOpenIdToken(r -> r.identityId(identity)).token();
                exchange(anonymousSts, roleArn, token, sessions);

                for (String denied : List.of("\"Bool\":{\"aws:SecureTransport\":\"false\"}",
                        "\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.0/8\",\"::1/128\"]}",
                        "\"StringLike\":{\"aws:UserAgent\":\"aws-sdk-java/*\"}")) {
                    iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(trustDenying(pool, denied)));

                    StsException refused = assertThrows(StsException.class,
                            () -> exchange(anonymousSts, roleArn, token, sessions), denied);
                    assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
                    sessions.add(publicClient.getCredentialsForIdentity(r -> r.identityId(identity)).credentials()
                            .accessKeyId());
                }
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                if (createdRoleArn != null) {
                    iam.deleteRole(r -> r.roleName(roleName));
                }
            }
        }
    }

    // Catches: a developer identity's token, whose iss claim is a URL, read in a trust policy with the URL's scheme, so
    // that a Deny naming its issuer as AWS writes it misses it.
    @Test
    void aDeveloperIdentitysTokenGivesItsIssuerWithoutTheScheme() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String roleName = "cognito-issuer-" + suffix;
        List<String> sessions = new ArrayList<>();
        try (CognitoIdentityClient admin = identities(ROOT); IamClient iam = iam(ROOT);
             CognitoIdentityClient publicClient = identities(AnonymousCredentialsProvider.create());
             StsClient anonymousSts = sts(AnonymousCredentialsProvider.create())) {
            String pool = pool(admin, suffix);
            String createdRoleArn = null;
            try {
                String roleArn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(
                        trustDenying(pool, issuerCondition("StringNotLike", PRINCIPAL)))).role().arn();
                createdRoleArn = roleArn;
                admin.setIdentityPoolRoles(r -> r.identityPoolId(pool).roles(Map.of("authenticated", roleArn)));
                GetOpenIdTokenForDeveloperIdentityResponse developer = admin.getOpenIdTokenForDeveloperIdentity(r ->
                        r.identityPoolId(pool).logins(Map.of(PROVIDER, "alice")));
                exchange(anonymousSts, roleArn, developer.token(), sessions);
                sessions.add(authenticated(publicClient, developer).accessKeyId());

                iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(
                        trustDenying(pool, issuerCondition("StringLike", PRINCIPAL))));
                StsException refused = assertThrows(StsException.class,
                        () -> exchange(anonymousSts, roleArn, developer.token(), sessions));
                assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
                assertThrows(CognitoIdentityException.class, () -> authenticated(publicClient, developer));
            } finally {
                sessions.forEach(key -> iamService.unregisterSession(ACCOUNT, key));
                admin.deleteIdentityPool(r -> r.identityPoolId(pool));
                if (createdRoleArn != null) {
                    iam.deleteRole(r -> r.roleName(roleName));
                }
            }
        }
    }

    private static String encoded(String header) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(header.getBytes(StandardCharsets.UTF_8));
    }

    /** The {@code iss} claim of a token, as Floci's log names who presented it. */
    private static String issuerOf(String token) {
        return new ObjectMapper().readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1])).path("iss").asString();
    }

    private static String issuerCondition(String operator, String issuer) {
        return "\"" + operator + "\":{\"aws:OriginIdentity/Issuer\":\"" + issuer + "\"}";
    }

    /** The enhanced flow's credentials for a developer identity's token. */
    private static Credentials authenticated(CognitoIdentityClient client,
                                             GetOpenIdTokenForDeveloperIdentityResponse developer) {
        return client.getCredentialsForIdentity(r -> r.identityId(developer.identityId())
                .logins(Map.of(PRINCIPAL, developer.token()))).credentials();
    }

    private void exchange(StsClient sts, String roleArn, String token, List<String> sessions) {
        AssumeRoleWithWebIdentityResponse response = sts.assumeRoleWithWebIdentity(r -> r.roleArn(roleArn)
                .roleSessionName("classic-state").webIdentityToken(token));
        sessions.add(response.credentials().accessKeyId());
    }

    /** A trust policy allowing the pool's identities the role, but not where {@code denied}, an operator, holds. */
    private String trustDenying(String pool, String denied) {
        String poolOnly = "\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\"" + pool + "\"}";
        String federated = "\"Principal\":{\"Federated\":\"" + PRINCIPAL
                + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":{" + poolOnly;
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\"," + federated
                + "}},{\"Effect\":\"Deny\"," + federated + "," + denied + "}}]}";
    }

    private String trust(String pool, String effect) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"" + effect
                + "\",\"Principal\":{\"Federated\":\"" + PRINCIPAL + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\","
                + "\"Condition\":{\"StringEquals\":{\"" + PRINCIPAL + ":aud\":\"" + pool + "\"},"
                + "\"ForAnyValue:StringEquals\":{\"" + PRINCIPAL + ":amr\":[\"authenticated\",\"unauthenticated\"]}}}}";
    }

    private String pool(CognitoIdentityClient client, String suffix) {
        return client.createIdentityPool(r -> r.identityPoolName("iam-" + suffix).allowUnauthenticatedIdentities(true)
                .allowClassicFlow(true).developerProviderName(PROVIDER)).identityPoolId();
    }

    private String poolWithoutTheBasicFlow(CognitoIdentityClient client, String suffix) {
        return client.createIdentityPool(r -> r.identityPoolName("iam-" + suffix).allowUnauthenticatedIdentities(false)
                .developerProviderName(PROVIDER)).identityPoolId();
    }

    private AwsCredentialsProvider session(String key, String secret, String token) {
        return StaticCredentialsProvider.create(AwsSessionCredentials.create(key, secret, token));
    }

    private CognitoIdentityClient identities(AwsCredentialsProvider credentials) {
        return CognitoIdentityClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(credentials).build();
    }

    private IamClient iam(AwsCredentialsProvider credentials) {
        return IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1).credentialsProvider(credentials).build();
    }

    private S3Client s3(AwsCredentialsProvider credentials) {
        return S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).credentialsProvider(credentials)
                .forcePathStyle(true).build();
    }

    private StsClient sts(AwsCredentialsProvider credentials) {
        return StsClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1).credentialsProvider(credentials).build();
    }
}
