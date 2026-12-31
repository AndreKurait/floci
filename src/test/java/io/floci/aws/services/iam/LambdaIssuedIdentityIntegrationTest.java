package io.floci.aws.services.iam;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real HTTP/crypto/issuer/store checks; Docker inspect is a fixture, not an actual Lambda launch gate. */
@QuarkusTest
@TestProfile(LambdaIssuedIdentityIntegrationTest.Enabled.class)
class LambdaIssuedIdentityIntegrationTest {
    private static final String BASE = "/_floci/lambda/issued-identities/";
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String IMAGE_ID = "sha256:" + "ef".repeat(32);
    private static final String CONTAINER = "a".repeat(64);
    private static final String START = "2026-10-10T00:00:00Z";
    private static final String DIGEST = "ab".repeat(32);
    private static final String REPOSITORY = "localhost:4566/000000000000/us-east-1/app";
    private static final String IMAGE = REPOSITORY + "@sha256:" + DIGEST;
    @Inject IamService iam;
    @Inject LambdaExecutionRoleCredentials issuer;
    @Inject LambdaFunctionStore functions;
    @InjectMock DockerClient docker;
    @TestHTTPResource("/")
    URI endpoint;
    private LambdaFunction function;
    private SessionCreds credentials;
    private String roleName;
    private final List<String> issuedKeys = new ArrayList<>();
    private final List<ManagementKey> managementKeys = new ArrayList<>();

    private record ManagementKey(String account, String user, SessionCreds credentials) {}

    public static class Enabled implements QuarkusTestProfile {
        @Override public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(DerivedSigningKeyIntegrationTest.enabledOverrides());
            overrides.put("floci.services.iam.lambda-identity-verification-enabled", "true");
            overrides.put("floci.auth.validate-signatures", "false");
            return overrides;
        }
    }

    @BeforeEach
    void currentNativeIssuerAndContainerFixture() throws Exception {
        roleName = "lambda-identity-" + UUID.randomUUID();
        String roleArn = query(Map.of("Action", "CreateRole", "RoleName", roleName,
                "AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[]}"), null)
                .statusCode(200).extract().path("CreateRoleResponse.CreateRoleResult.Role.Arn");
        function = new LambdaFunction();
        function.setAccountId(ACCOUNT);
        function.setFunctionName("proof-" + UUID.randomUUID());
        function.setFunctionArn("arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:" + function.getFunctionName());
        function.setVersion("$LATEST");
        function.setRole(roleArn);
        function.setCodeSha256("A".repeat(43) + "=");
        function.setRevisionId(UUID.randomUUID().toString());
        functions.saveForAccount(ACCOUNT, REGION, function);
        credentials = issuer.forFunction(function).orElseThrow();
        issuedKeys.add(credentials.accessKeyId());
        issuer.bindContainer(function, credentials.accessKeyId(), CONTAINER);
        issuer.bindStartedContainer(function, credentials.accessKeyId(), CONTAINER, START);
        container(true, START);
    }

    @AfterEach
    void deleteOwnedIssuerFixtures() {
        for (String key : issuedKeys) {
            issuer.unregister(ACCOUNT, key);
            assertTrue(iam.issuedSessionCandidates(key).isEmpty());
        }
        if (function != null) {
            RequestScopes.runAs(ACCOUNT, () -> functions.delete(REGION, function.getFunctionName()));
            assertTrue(functions.getForAccount(ACCOUNT, REGION, function.getFunctionName()).isEmpty());
        }
        if (roleName != null) {
            query(Map.of("Action", "DeleteRole", "RoleName", roleName), null).statusCode(200);
        }
        managementKeys.forEach(LambdaIssuedIdentityIntegrationTest::deleteKeyAndUser);
    }

    @Test
    void numericLocalAccountKeepsExistingRoutingWithoutAcquiringLambdaIdentity() {
        given().filter(AwsRequestSigner.signedAs("111122223333", "test", "sts"))
                .contentType("application/x-www-form-urlencoded").body("Action=GetCallerIdentity")
                .post("/").then().statusCode(200)
                .body("GetCallerIdentityResponse.GetCallerIdentityResult.Account", equalTo("111122223333"));
    }

    @Test
    void rootProofAndOneHopSignedAssumeRoleReturnOriginalExecution() throws Exception {
        ValidatableResponse rootResponse = verify(credentials, Instant.now()).statusCode(200)
                .body("kind", equalTo("LAMBDA_EXECUTION"))
                .body("lambda.containerId", equalTo(CONTAINER))
                .body("lambda.functionArn", equalTo(function.getFunctionArn()))
                .body("lambda.roleArn", equalTo(function.getRole()));
        String root = rootResponse.extract().asString();
        String rootPrincipal = rootResponse.extract().path("lambda.principalId");
        assertFalse(root.contains(credentials.secretAccessKey()));
        assertFalse(root.contains(credentials.sessionToken()));
        SessionCreds derived = assume(credentials, true);
        String expiry = verify(derived, Instant.now()).statusCode(200)
                .body("kind", equalTo("LAMBDA_ASSUMED_ROLE"))
                .body("roleArn", equalTo(function.getRole()))
                .body("lambda.principalId", equalTo(rootPrincipal))
                .body("lambda.roleArn", equalTo(function.getRole()))
                .body("lambda.functionArn", equalTo(function.getFunctionArn()))
                .body("lambda.containerId", equalTo(CONTAINER))
                .body("lambda.codeSha256", equalTo(function.getCodeSha256())).extract().path("expiresAt");
        assertTrue(Instant.parse(expiry).isBefore(Instant.now().plusSeconds(61)));
        issuer.unregister(ACCOUNT, credentials.accessKeyId());
        verify(derived, Instant.now()).statusCode(403);
    }

    @Test
    void aPublishedVersionLeavesTheRunningFunctionsIdentityAndNewCodeEndsIt() throws Exception {
        function.revisePublished();
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(200).body("kind", equalTo("LAMBDA_EXECUTION"));
        function.revise();
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(403);
    }

    @Test
    void theEndpointsForSessionsVerifyAndDeriveForAFunctionTooButLookNoneUp() throws Exception {
        Map<String, String> proof = IssuedSessionIntegrationTest.proof(credentials.accessKeyId(), credentials.sessionToken(),
                credentials.secretAccessKey());
        given().contentType("application/json").body(proof).post("/_floci/iam/issued-sessions/verify").then().statusCode(200)
                .body("kind", equalTo("LAMBDA_EXECUTION")).body("roleArn", equalTo(function.getRole()));
        DerivedSigningKeyIntegrationTest.derive(DerivedSigningKeyIntegrationTest.request(
                credentials.accessKeyId(), credentials.sessionToken(), "signing")).then().statusCode(200)
                .body("credentialKind", equalTo("LAMBDA_EXECUTION"));
        given().filter(lookupSigner()).contentType("application/json")
                .body(Map.of("correlationId", "function", "accessKeyId", credentials.accessKeyId()))
                .post("/_floci/iam/issued-sessions/lookup").then().statusCode(403);
        issuer.unregister(ACCOUNT, credentials.accessKeyId());
        given().contentType("application/json").body(proof).post("/_floci/iam/issued-sessions/verify").then().statusCode(403);
        DerivedSigningKeyIntegrationTest.derive(DerivedSigningKeyIntegrationTest.request(
                credentials.accessKeyId(), credentials.sessionToken(), "signing")).then().statusCode(403)
                .body("code", equalTo("DerivedSigningKeyRefused"));
    }

    @Test
    void presignedAssumeRoleKeepsVerifiedExecutionLineageAndRejectsTampering() throws Exception {
        String rootPrincipal = verify(credentials, Instant.now()).statusCode(200)
                .extract().path("lambda.principalId");
        Map<String, String> parameters = Map.of("X-Amz-Security-Token", credentials.sessionToken());
        String body = form(Map.of("Action", "AssumeRole", "Version", "2011-06-15",
                "RoleArn", function.getRole(), "RoleSessionName", "presigned-child"));
        byte[] signedBody = body.getBytes(StandardCharsets.UTF_8);
        AwsRequestSigner signer = AwsRequestSigner.signedAs(credentials.accessKeyId(),
                credentials.secretAccessKey(), "sts");
        URI signed = signer.presignedUri("POST", endpoint, parameters, signedBody);
        ValidatableResponse response = given().urlEncodingEnabled(false)
                .contentType("application/x-www-form-urlencoded").body(body).post(signed).then().statusCode(200);
        String prefix = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        SessionCreds derived = new SessionCreds(response.extract().path(prefix + "AccessKeyId"),
                response.extract().path(prefix + "SecretAccessKey"), response.extract().path(prefix + "SessionToken"));
        issuedKeys.add(derived.accessKeyId());
        verify(derived, Instant.now()).statusCode(200)
                .body("kind", equalTo("LAMBDA_ASSUMED_ROLE"))
                .body("roleArn", equalTo(function.getRole()))
                .body("lambda.principalId", equalTo(rootPrincipal))
                .body("lambda.roleArn", equalTo(function.getRole()))
                .body("lambda.functionArn", equalTo(function.getFunctionArn()))
                .body("lambda.codeSha256", equalTo(function.getCodeSha256()))
                .body("lambda.containerId", equalTo(CONTAINER));
        given().urlEncodingEnabled(false).contentType("application/x-www-form-urlencoded").body(body)
                .post(signer.withSecret("wrong-secret").presignedUri("POST", endpoint, parameters, signedBody))
                .then().statusCode(403);
        issuer.unregister(ACCOUNT, credentials.accessKeyId());
        verify(derived, Instant.now()).statusCode(403);
    }

    @Test
    void exactLookupReturnsSelectedRootOrDerivedKeyOnlyAndRefusesRevocation() throws Exception {
        SessionCreds derived = assume(credentials, true);
        for (SessionCreds selected : List.of(credentials, derived)) {
            Map<String, Object> verified = verify(selected, Instant.now()).statusCode(200).extract().as(Map.class);
            assertFalse(verified.containsKey("accessKeyId"));
            for (String selector : List.of("accessKeyId", "principalId", "principalArn")) {
                String value = selector.equals("accessKeyId") ? selected.accessKeyId() : (String) verified.get(selector);
                Map<String, Object> identity = given().filter(lookupSigner()).contentType("application/json")
                        .body(Map.of("correlationId", "binding", selector, value)).post(BASE + "lookup")
                        .then().statusCode(200).extract().as(Map.class);
                if (selector.equals("accessKeyId")) {
                    assertEquals(selected.accessKeyId(), identity.get("accessKeyId"));
                } else {
                    assertFalse(identity.containsKey("accessKeyId"));
                }
                assertFalse(identity.containsValue(selected.secretAccessKey()));
                assertFalse(identity.containsValue(selected.sessionToken()));
            }
        }
        issuer.unregister(ACCOUNT, credentials.accessKeyId());
        for (SessionCreds selected : List.of(credentials, derived)) {
            given().filter(lookupSigner()).contentType("application/json")
                    .body(Map.of("correlationId", "revoked", "accessKeyId", selected.accessKeyId()))
                    .post(BASE + "lookup").then().statusCode(403);
        }
    }

    @Test
    void lookupRejectsUnsignedAndForgedSelectorsWithoutLeakingMetadata() throws Exception {
        Map<String, Object> identity = verify(credentials, Instant.now()).statusCode(200).extract().as(Map.class);
        for (String selector : List.of("accessKeyId", "principalId", "principalArn")) {
            String value = selector.equals("accessKeyId") ? credentials.accessKeyId() : (String) identity.get(selector);
            Map<String, String> request = Map.of("correlationId", "authentication", selector, value);
            given().filter(lookupSigner()).contentType("application/json").body(request)
                    .post(BASE + "lookup").then().statusCode(200);
            given().contentType("application/json").body(request).post(BASE + "lookup")
                    .then().statusCode(403).header("Cache-Control", "no-store")
                    .body("code", equalTo("LambdaIdentityVerificationFailed"));
            for (AwsRequestSigner caller : List.of(lookupSigner().withSecret("wrong-secret"),
                    lookupSigner().withSessionToken("wrong-token"),
                    AwsRequestSigner.signedAs(ACCOUNT, "test", "lambda"),
                    AwsRequestSigner.signedAs("test", "test", "lambda"))) {
                given().filter(caller).contentType("application/json").body(request).post(BASE + "lookup")
                        .then().statusCode(403).header("Cache-Control", "no-store")
                        .body("code", equalTo("LambdaIdentityVerificationFailed"));
            }
        }
    }

    @Test
    void registeredOwnerCanInspectWhileRegisteredForeignCallerCannot() throws Exception {
        ManagementKey owner = managementKey(ACCOUNT);
        ManagementKey foreign = managementKey("111122223333");
        SessionCreds derived = assume(credentials, true);
        Map<String, Object> derivedIdentity = verify(derived, Instant.now()).statusCode(200).extract().as(Map.class);
        for (SessionCreds selected : List.of(credentials, derived)) {
            Map<String, Object> identity = verify(selected, Instant.now()).statusCode(200).extract().as(Map.class);
            for (String selector : List.of("accessKeyId", "principalId", "principalArn")) {
                String value = selector.equals("accessKeyId") ? selected.accessKeyId() : (String) identity.get(selector);
                Map<String, String> request = Map.of("correlationId", "account-scope", selector, value);
                AwsRequestSigner ownerSigner = AwsRequestSigner.signedAs(owner.credentials().accessKeyId(),
                        owner.credentials().secretAccessKey(), "lambda");
                given().filter(ownerSigner).contentType("application/json").body(request).post(BASE + "lookup")
                        .then().statusCode(200).body("lambda.accountId", equalTo(ACCOUNT));
                AwsRequestSigner foreignSigner = AwsRequestSigner.signedAs(foreign.credentials().accessKeyId(),
                        foreign.credentials().secretAccessKey(), "lambda");
                given().filter(foreignSigner).contentType("application/json").body(request).post(BASE + "lookup")
                        .then().statusCode(403).header("Cache-Control", "no-store")
                        .body("code", equalTo("LambdaIdentityVerificationFailed"));
            }
        }
        for (String selector : List.of("principalArn", "principalId")) {
            Map<String, String> request = Map.of("correlationId", "issuer-scope",
                    selector, (String) derivedIdentity.get(selector));
            AwsRequestSigner ownerSigner = AwsRequestSigner.signedAs(owner.credentials().accessKeyId(),
                    owner.credentials().secretAccessKey(), "iam");
            given().filter(ownerSigner).contentType("application/json").body(request)
                    .post("/_floci/iam/issued-sessions/lookup").then().statusCode(200);
            AwsRequestSigner foreignSigner = AwsRequestSigner.signedAs(foreign.credentials().accessKeyId(),
                    foreign.credentials().secretAccessKey(), "iam");
            given().filter(foreignSigner).contentType("application/json").body(request)
                    .post("/_floci/iam/issued-sessions/lookup").then().statusCode(403)
                    .body("code", equalTo("IssuedSessionVerificationFailed"));
        }
    }

    @Test
    void lookupRequiresTheSignedBodyAndACompleteAuthenticationHeader() throws Exception {
        String body = JacksonConfig.jsonMapper().writeValueAsString(Map.of(
                "correlationId", "body-integrity", "accessKeyId", credentials.accessKeyId()));
        Map<String, String> headers = lookupSigner().headersFor("POST", endpoint.resolve(BASE + "lookup"),
                Map.of(), body.getBytes(StandardCharsets.UTF_8));
        given().headers(headers).contentType("application/json").body(body).post(BASE + "lookup")
                .then().statusCode(200);
        given().headers(headers).contentType("application/json").body(body + " ").post(BASE + "lookup")
                .then().statusCode(403).header("Cache-Control", "no-store")
                .body("code", equalTo("LambdaIdentityVerificationFailed"));
        given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + credentials.accessKeyId()
                        + "/20261020/us-east-1/lambda/aws4_request")
                .header("X-Amz-Security-Token", credentials.sessionToken())
                .contentType("application/json").body(body).post(BASE + "lookup")
                .then().statusCode(403).header("Cache-Control", "no-store")
                .body("code", equalTo("LambdaIdentityVerificationFailed"));
    }

    @Test
    void derivedForeignRoleDoesNotTransferTheOriginalExecutionInspectionScope() throws Exception {
        String foreignAccount = "111122223333";
        ManagementKey owner = managementKey(ACCOUNT);
        ManagementKey foreign = managementKey(foreignAccount);
        String targetName = "inspection-target-" + UUID.randomUUID();
        String targetArn = queryAs(foreignAccount, Map.of("Action", "CreateRole", "RoleName", targetName,
                "AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[]}"))
                .statusCode(200).extract().path("CreateRoleResponse.CreateRoleResult.Role.Arn");
        try {
            ValidatableResponse assumed = query(Map.of("Action", "AssumeRole", "RoleArn", targetArn,
                    "RoleSessionName", "inspection-hop"), credentials).statusCode(200);
            String prefix = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
            SessionCreds derived = new SessionCreds(assumed.extract().path(prefix + "AccessKeyId"),
                    assumed.extract().path(prefix + "SecretAccessKey"),
                    assumed.extract().path(prefix + "SessionToken"));
            issuedKeys.add(derived.accessKeyId());
            Map<String, Object> identity = verify(derived, Instant.now()).statusCode(200)
                    .body("accountId", equalTo(foreignAccount)).body("lambda.accountId", equalTo(ACCOUNT))
                    .extract().as(Map.class);
            for (String selector : List.of("accessKeyId", "principalId", "principalArn")) {
                String value = selector.equals("accessKeyId") ? derived.accessKeyId() : (String) identity.get(selector);
                Map<String, String> request = Map.of("correlationId", "lineage-scope", selector, value);
                AwsRequestSigner ownerSigner = AwsRequestSigner.signedAs(owner.credentials().accessKeyId(),
                        owner.credentials().secretAccessKey(), "lambda");
                AwsRequestSigner foreignSigner = AwsRequestSigner.signedAs(foreign.credentials().accessKeyId(),
                        foreign.credentials().secretAccessKey(), "lambda");
                given().filter(ownerSigner).contentType("application/json").body(request).post(BASE + "lookup")
                        .then().statusCode(200).body("lambda.accountId", equalTo(ACCOUNT));
                given().filter(foreignSigner).contentType("application/json").body(request).post(BASE + "lookup")
                        .then().statusCode(403).body("code", equalTo("LambdaIdentityVerificationFailed"));
                given().filter(ownerSigner).contentType("application/json").body(request)
                        .post("/_floci/iam/issued-sessions/lookup").then().statusCode(403);
                given().filter(foreignSigner).contentType("application/json").body(request)
                        .post("/_floci/iam/issued-sessions/lookup").then().statusCode(200)
                        .body("accountId", equalTo(foreignAccount)).body("originAccountId", equalTo(ACCOUNT));
            }
        } finally {
            queryAs(foreignAccount, Map.of("Action", "DeleteRole", "RoleName", targetName)).statusCode(200);
        }
    }

    @Test
    void wrongSignatureTokenExpiredAndFutureProofCannotRefreshObservation() throws Exception {
        Map<String, String> proof = proof(credentials, Instant.now());
        proof.put("signature", "0".repeat(64));
        post(proof).statusCode(403);
        proof = proof(credentials, Instant.now());
        proof.put("sessionToken", "wrong");
        post(proof).statusCode(403);
        verify(credentials, Instant.now().minusSeconds(61)).statusCode(403);
        verify(credentials, Instant.now().plusSeconds(10)).statusCode(403);
    }

    @Test
    void roleReplacementAndCodeChangeRefuseExistingRootAndDerived() throws Exception {
        SessionCreds derived = assume(credentials, true);
        function.setCodeSha256("B".repeat(43) + "=");
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(403);
        verify(derived, Instant.now()).statusCode(403);
        function.setCodeSha256("A".repeat(43) + "=");
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(200);
        verify(derived, Instant.now()).statusCode(200);
        query(Map.of("Action", "DeleteRole", "RoleName", roleName), null).statusCode(200);
        query(Map.of("Action", "CreateRole", "RoleName", roleName,
                "AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[]}"), null).statusCode(200);
        verify(credentials, Instant.now()).statusCode(403);
        verify(derived, Instant.now()).statusCode(403);
    }

    @Test
    void retiredOrRestartedContainerCannotReuseExecutionProof() throws Exception {
        container(false, START);
        verify(credentials, Instant.now()).statusCode(403);
        container(true, "2026-10-10T00:01:00Z");
        verify(credentials, Instant.now()).statusCode(403);
    }

    @Test
    void headerOnlyAssumptionAndTwoHopSessionCannotAcquireLineage() throws Exception {
        SessionCreds unsigned = assume(credentials, false);
        verify(unsigned, Instant.now()).statusCode(403);
        SessionCreds first = assume(credentials, true);
        SessionCreds second = assume(first, true);
        verify(second, Instant.now()).statusCode(403);
        query(Map.of("Action", "AssumeRole", "RoleArn", function.getRole(), "RoleSessionName", "forged"),
                new SessionCreds(credentials.accessKeyId(), "wrong", credentials.sessionToken())).statusCode(403);
    }

    @Test
    void ambiguousPrincipalRefusesLookupWhileExactIssuedKeysRemainBounded() throws Exception {
        SessionCreds another = issuer.forFunction(function).orElseThrow();
        issuedKeys.add(another.accessKeyId());
        issuer.bindContainer(function, another.accessKeyId(), CONTAINER);
        issuer.bindStartedContainer(function, another.accessKeyId(), CONTAINER, START);
        String principal = verify(credentials, Instant.now()).statusCode(200).extract().path("principalId");
        verify(another, Instant.now()).statusCode(200);
        given().filter(lookupSigner()).contentType("application/json")
                .body(Map.of("correlationId", "lookup", "principalId", principal))
                .post(BASE + "lookup").then().statusCode(403);
    }

    @Test
    void restoredOrManuallyRegisteredSessionDoesNotBecomeNativeExecution() throws Exception {
        String principal = verify(credentials, Instant.now()).statusCode(200).extract().path("principalId");
        RequestScopes.runAs(ACCOUNT, () -> iam.registerLambdaExecutionRoleSession(ACCOUNT,
                credentials.accessKeyId(), credentials.secretAccessKey(), credentials.sessionToken(),
                function.getRole(), function.getFunctionName(), principal));
        verify(credentials, Instant.now()).statusCode(403);
    }

    @Test
    void aFunctionFromAnImageIsIdentifiedByTheDigestItWasDeployedWith() throws Exception {
        asImage(DIGEST);
        SessionCreds derived = assume(credentials, true);
        for (SessionCreds session : List.of(credentials, derived)) {
            verify(session, Instant.now()).statusCode(200).body("lambda.codeSha256", equalTo(DIGEST))
                    .body("lambda.functionArn", equalTo(function.getFunctionArn()));
        }
        container(false, START, IMAGE);
        verify(credentials, Instant.now()).statusCode(403);
        container(true, START, IMAGE);
        verify(credentials, Instant.now()).statusCode(200);
        issuer.unregister(ACCOUNT, credentials.accessKeyId());
        verify(credentials, Instant.now()).statusCode(403);
        verify(derived, Instant.now()).statusCode(403);
    }

    @Test
    void aFunctionFromAnImageIsRefusedOnceItsImageOrRoleIsAnother() throws Exception {
        asImage(DIGEST);
        function.setResolvedImageUri(REPOSITORY + "@sha256:" + "cd".repeat(32));
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(403);
        function.setResolvedImageUri(REPOSITORY + "@sha256:" + DIGEST);
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(200);
        String role = function.getRole();
        function.setRole(role + "-another");
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(403);
        function.setRole(role);
    }

    @Test
    void aContainerOfAnotherImageThanTheDeployedOneIsRefused() throws Exception {
        asImage(DIGEST);
        for (String runs : List.of(REPOSITORY + "@sha256:" + "cd".repeat(32), DIGEST, REPOSITORY + ":v1")) {
            container(true, START, runs);
            verify(credentials, Instant.now()).statusCode(403);
        }
        container(true, START, IMAGE);
        verify(credentials, Instant.now()).statusCode(200);
        container(true, START);
        verify(credentials, Instant.now()).statusCode(403);
    }

    /** As in Docker's containerd image store, for an image that no tag names any more. */
    @Test
    void anImageWithoutANameIsKnownByItsIdWhereThatIsItsDigest() throws Exception {
        asImage(DIGEST);
        containerOf("sha256:" + DIGEST);
        verify(credentials, Instant.now()).statusCode(200).body("lambda.codeSha256", equalTo(DIGEST));
        for (String id : List.of("sha256:" + "cd".repeat(32), DIGEST)) {
            containerOf(id);
            verify(credentials, Instant.now()).statusCode(403);
        }
        containerOf("sha256:" + DIGEST);
        function.setResolvedImageUri(REPOSITORY + "@sha256:" + "cd".repeat(32));
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(403);
    }

    @Test
    void aPublishedVersionFromAnImageKeepsItsIdentityWhenTheFunctionGetsAnotherImage() throws Exception {
        asImage(DIGEST);
        LambdaFunction version = new LambdaFunction();
        version.setAccountId(ACCOUNT);
        version.setFunctionName(function.getFunctionName());
        version.setFunctionArn(function.getFunctionArn() + ":1");
        version.setVersion("1");
        version.setRole(function.getRole());
        version.setPackageType("Image");
        version.setImageUri(REPOSITORY + ":v1");
        version.setResolvedImageUri(REPOSITORY + "@sha256:" + DIGEST);
        version.setRevisionId(UUID.randomUUID().toString());
        functions.saveForAccount(ACCOUNT, REGION, version);
        SessionCreds ofVersion = bound(version);
        function.setResolvedImageUri(REPOSITORY + "@sha256:" + "cd".repeat(32));
        function.revise();
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(credentials, Instant.now()).statusCode(403);
        verify(ofVersion, Instant.now()).statusCode(200).body("lambda.functionVersion", equalTo("1"))
                .body("lambda.codeSha256", equalTo(DIGEST));
    }

    @Test
    void aFunctionWhoseImageHasNoKnownDigestStaysRefusedAlsoWhenItIsLearntLater() throws Exception {
        function.setPackageType("Image");
        function.setImageUri(REPOSITORY + ":v1");
        function.setResolvedImageUri(null);
        functions.saveForAccount(ACCOUNT, REGION, function);
        SessionCreds older = bound(function);
        container(true, START, IMAGE);
        verify(older, Instant.now()).statusCode(403);
        function.setResolvedImageUri(REPOSITORY + "@sha256:" + DIGEST);
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(older, Instant.now()).statusCode(403);
    }

    @Test
    void eachKindOfPackageKeepsItsOwnFormOfHash() throws Exception {
        function.setCodeSha256(DIGEST);
        functions.saveForAccount(ACCOUNT, REGION, function);
        verify(bound(function), Instant.now()).statusCode(403);
        asImage("A".repeat(43) + "=");
        container(true, START, REPOSITORY + "@sha256:" + function.getCodeSha256());
        verify(credentials, Instant.now()).statusCode(403);
    }

    @Test
    void aFunctionFromAnImageAndAFederatedUserAreEachVerifiedAsWhatTheyAreAndEndAlone() throws Exception {
        asImage(DIGEST);
        ManagementKey user = managementKey(ACCOUNT);
        ValidatableResponse issued = query(Map.of("Action", "GetFederationToken", "Name", "visitor", "Policy", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}"""),
                user.credentials()).statusCode(200);
        String prefix = "GetFederationTokenResponse.GetFederationTokenResult.Credentials.";
        SessionCreds visitor = new SessionCreds(issued.extract().path(prefix + "AccessKeyId"),
                issued.extract().path(prefix + "SecretAccessKey"), issued.extract().path(prefix + "SessionToken"));

        verifySession(credentials).statusCode(200).body("kind", equalTo("LAMBDA_EXECUTION"))
                .body("roleArn", equalTo(function.getRole())).body("issuerArn", nullValue());
        verify(credentials, Instant.now()).statusCode(200).body("lambda.codeSha256", equalTo(DIGEST));
        verifySession(visitor).statusCode(200).body("kind", equalTo("FEDERATED_USER"))
                .body("issuerArn", equalTo("arn:aws:iam::" + ACCOUNT + ":user/" + user.user()))
                .body("roleArn", nullValue());
        verify(visitor, Instant.now()).statusCode(403);
        verifySession(new SessionCreds(visitor.accessKeyId(), visitor.secretAccessKey(), credentials.sessionToken()))
                .statusCode(403);
        verifySession(new SessionCreds(credentials.accessKeyId(), credentials.secretAccessKey(), visitor.sessionToken()))
                .statusCode(403);

        container(true, START, REPOSITORY + "@sha256:" + "cd".repeat(32));
        verify(credentials, Instant.now()).statusCode(403);
        verifySession(visitor).statusCode(200);
        container(true, START, IMAGE);

        deleteKeyAndUser(user);
        managementKeys.remove(user);
        verifySession(visitor).statusCode(403);
        verifySession(credentials).statusCode(200);
        verify(credentials, Instant.now()).statusCode(200);
    }

    private static ValidatableResponse verifySession(SessionCreds session) throws Exception {
        return given().contentType("application/json").body(IssuedSessionIntegrationTest.proof(
                session.accessKeyId(), session.sessionToken(), session.secretAccessKey()))
                .post("/_floci/iam/issued-sessions/verify").then();
    }

    private static void deleteKeyAndUser(ManagementKey key) {
        queryAs(key.account(), Map.of("Action", "DeleteAccessKey", "UserName", key.user(),
                "AccessKeyId", key.credentials().accessKeyId())).statusCode(200);
        queryAs(key.account(), Map.of("Action", "DeleteUser", "UserName", key.user())).statusCode(200);
    }

    private void asImage(String digest) throws Exception {
        function.setPackageType("Image");
        function.setImageUri(REPOSITORY + ":v1");
        function.setResolvedImageUri(REPOSITORY + "@sha256:" + digest);
        functions.saveForAccount(ACCOUNT, REGION, function);
        credentials = bound(function);
        container(true, START, IMAGE);
    }

    private SessionCreds bound(LambdaFunction of) {
        SessionCreds issued = issuer.forFunction(of).orElseThrow();
        issuedKeys.add(issued.accessKeyId());
        issuer.bindContainer(of, issued.accessKeyId(), CONTAINER);
        issuer.bindStartedContainer(of, issued.accessKeyId(), CONTAINER, START);
        return issued;
    }

    private SessionCreds assume(SessionCreds parent, boolean signed) {
        Map<String, String> parameters = Map.of("Action", "AssumeRole", "RoleArn", function.getRole(),
                "RoleSessionName", "child-" + UUID.randomUUID());
        ValidatableResponse response;
        if (signed) {
            response = query(parameters, parent);
        } else {
            response = given().contentType("application/x-www-form-urlencoded").body(form(parameters)).post("/").then();
        }
        response.statusCode(200);
        String prefix = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        SessionCreds derived = new SessionCreds(response.extract().path(prefix + "AccessKeyId"),
                response.extract().path(prefix + "SecretAccessKey"), response.extract().path(prefix + "SessionToken"));
        issuedKeys.add(derived.accessKeyId());
        return derived;
    }

    private ValidatableResponse query(Map<String, String> parameters, SessionCreds session) {
        AwsRequestSigner signer = session == null ? AwsRequestSigner.signedAs("test", "test", "iam")
                : AwsRequestSigner.signedAs(session.accessKeyId(), session.secretAccessKey(), "sts")
                .withSessionToken(session.sessionToken());
        return given().filter(signer).contentType("application/x-www-form-urlencoded").body(form(parameters)).post("/").then();
    }

    private static String form(Map<String, String> parameters) {
        return parameters.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    private void container(boolean running, String start) throws Exception {
        container(running, start, null);
    }

    /** A running container of an image that has an ID and no name. */
    private void containerOf(String imageId) throws Exception {
        container(true, START, null, imageId);
    }

    private void container(boolean running, String start, String image) throws Exception {
        container(running, start, image, IMAGE_ID);
    }

    private void container(boolean running, String start, String image, String imageId) throws Exception {
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd(CONTAINER)).thenReturn(command);
        when(command.exec()).thenReturn(JacksonConfig.jsonMapper().readValue("{\"Id\":\"" + CONTAINER
                + "\",\"State\":{\"Running\":" + running + ",\"StartedAt\":\"" + start + "\"}"
                + ",\"Image\":\"" + imageId + "\",\"Config\":{\"Image\":\"" + IMAGE + "\"}}", InspectContainerResponse.class));
        InspectImageCmd ofImage = mock(InspectImageCmd.class);
        when(docker.inspectImageCmd(imageId)).thenReturn(ofImage);
        when(ofImage.exec()).thenReturn(JacksonConfig.jsonMapper().readValue("{\"Id\":\"" + imageId + "\",\"RepoDigests\":["
                + (image == null ? "" : "\"" + image + "\"") + "]}", InspectImageResponse.class));
    }

    private AwsRequestSigner lookupSigner() {
        return AwsRequestSigner.signedAs(credentials.accessKeyId(), credentials.secretAccessKey(), "lambda")
                .withSessionToken(credentials.sessionToken());
    }

    private ManagementKey managementKey(String account) {
        String name = "identity-inspector-" + UUID.randomUUID();
        queryAs(account, Map.of("Action", "CreateUser", "UserName", name)).statusCode(200);
        ValidatableResponse response = queryAs(account, Map.of("Action", "CreateAccessKey", "UserName", name))
                .statusCode(200);
        String prefix = "CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.";
        ManagementKey key = new ManagementKey(account, name, new SessionCreds(
                response.extract().path(prefix + "AccessKeyId"),
                response.extract().path(prefix + "SecretAccessKey"), null));
        managementKeys.add(key);
        return key;
    }

    private static ValidatableResponse queryAs(String account, Map<String, String> parameters) {
        return given().filter(AwsRequestSigner.signedAs(account, "test", "iam"))
                .contentType("application/x-www-form-urlencoded").body(form(parameters)).post("/").then();
    }

    private ValidatableResponse verify(SessionCreds session, Instant timestamp) throws Exception {
        return post(proof(session, timestamp));
    }
    private ValidatableResponse post(Map<String, String> request) {
        return given().contentType("application/json").body(request).post(BASE + "verify").then();
    }
    static Map<String, String> proof(SessionCreds session, Instant timestamp) throws Exception {
        String time = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(timestamp);
        String date = time.substring(0, 8);
        String text = "AWS4-HMAC-SHA256\n" + time + "\n" + date + "/us-east-1/sts/aws4_request\n" + "a".repeat(64);
        String signature = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey(session.secretAccessKey(), date, "us-east-1", "sts"), text));
        return new HashMap<>(Map.of("correlationId", "identity-test", "accessKeyId", session.accessKeyId(),
                "sessionToken", session.sessionToken(), "stringToSign", text, "signature", signature));
    }
}
