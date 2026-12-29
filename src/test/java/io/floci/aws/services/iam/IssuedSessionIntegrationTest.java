package io.floci.aws.services.iam;

import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.SigV4aSigning;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(IssuedSessionIntegrationTest.Enabled.class)
class IssuedSessionIntegrationTest {
    private static final String BASE = "/_floci/iam/issued-sessions/";
    private final List<String> roleNames = new ArrayList<>();
    private final List<String> issuedKeys = new ArrayList<>();
    private final List<String> policyArns = new ArrayList<>();
    @Inject
    IamService iam;

    @TestHTTPResource(BASE + "lookup")
    URI lookupUri;

    public static class Enabled implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.iam.issued-session-verification-enabled", "true",
                    "floci.auth.validate-signatures", "false");
        }
    }

    @AfterEach
    void deleteRoles() {
        for (String key : issuedKeys) {
            iam.unregisterSession("000000000000", key);
            assertTrue(iam.issuedSessionCandidates(key).isEmpty());
        }
        for (String name : roleNames) {
            query("iam", Map.of("Action", "DeleteRole", "RoleName", name)).statusCode(200);
        }
        for (String arn : policyArns) {
            query("iam", Map.of("Action", "DeletePolicy", "PolicyArn", arn)).statusCode(200);
        }
    }

    @Test
    void malformedProbeUniquelyIdentifiesEnabledFacility() {
        for (String operation : List.of("verify", "lookup")) {
            given().contentType("application/json").body("{}").post(BASE + operation)
                    .then().statusCode(400).header("Cache-Control", "no-store")
                    .body("code", equalTo("InvalidIssuedSessionRequest"));
        }
    }

    @Test
    void publicAssumeRoleProofAndColdExactLookupsAgreeWithPublicCallerIdentity() throws Exception {
        ValidatableResponse assumed = assume(null, false);
        String key = field(assumed, "Credentials.AccessKeyId");
        String token = field(assumed, "Credentials.SessionToken");
        String secret = field(assumed, "Credentials.SecretAccessKey");
        String arn = field(assumed, "AssumedRoleUser.Arn");
        String principal = field(assumed, "AssumedRoleUser.AssumedRoleId");
        Map<String, String> request = proof(key, token, secret);
        String response = given().contentType("application/json").body(request).post(BASE + "verify")
                .then().statusCode(200).body("operation", equalTo("Verify"))
                .body("principalArn", equalTo(arn)).body("principalId", equalTo(principal))
                .body("sessionPolicyPresent", equalTo(false)).extract().asString();
        assertFalse(response.contains(key));
        assertFalse(response.contains(token));
        assertFalse(response.contains(secret));
        for (Map.Entry<String, String> selector : Map.of("accessKeyId", key, "principalArn", arn, "principalId", principal).entrySet()) {
            Map<String, Object> identity = given().filter(signed(assumed)).contentType("application/json")
                    .body(Map.of("correlationId", "cold",
                    selector.getKey(), selector.getValue())).post(BASE + "lookup")
                    .then().statusCode(200).body("operation", equalTo("Lookup"))
                    .body("principalArn", equalTo(arn)).body("principalId", equalTo(principal)).extract().as(Map.class);
            if (selector.getKey().equals("accessKeyId")) {
                assertEquals(key, identity.get("accessKeyId"));
            } else {
                assertFalse(identity.containsKey("accessKeyId"));
            }
        }
        given().formParam("Action", "GetCallerIdentity")
                .header("Authorization", authorization("sts", key))
                .header("X-Amz-Security-Token", token).post("/").then().statusCode(200)
                .body("GetCallerIdentityResponse.GetCallerIdentityResult.Arn", equalTo(arn));
        request.put("signature", "0".repeat(64));
        given().contentType("application/json").body(request).post(BASE + "verify")
                .then().statusCode(403).body("code", equalTo("IssuedSessionVerificationFailed"));
    }

    @Test
    void publicAssumeRoleSigV4aProofIsVerifiedThroughTheEndpoint() {
        // A SigV4A caller (for example a service signing AWS4-ECDSA-P256-SHA256 with an assumed role) sends a
        // DER ECDSA signature, not SigV4's 64-digit HMAC; the endpoint must hand it to the verifier.
        ValidatableResponse assumed = assume(null, false);
        String key = field(assumed, "Credentials.AccessKeyId");
        String token = field(assumed, "Credentials.SessionToken");
        String secret = field(assumed, "Credentials.SecretAccessKey");
        String timestamp = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now());
        String text = "AWS4-ECDSA-P256-SHA256\n" + timestamp + "\n" + timestamp.substring(0, 8) + "/es/aws4_request\n"
                + "a".repeat(64);
        Map<String, String> request = new HashMap<>(Map.of("correlationId", "integration-4a", "accessKeyId", key,
                "sessionToken", token, "stringToSign", text, "signature", SigV4aSigning.sign(key, secret, text)));
        given().contentType("application/json").body(request).post(BASE + "verify")
                .then().statusCode(200).body("operation", equalTo("Verify"))
                .body("principalArn", equalTo(field(assumed, "AssumedRoleUser.Arn")));
        request.put("signature", SigV4aSigning.sign(key, "not-" + secret, text));
        given().contentType("application/json").body(request).post(BASE + "verify")
                .then().statusCode(403).body("code", equalTo("IssuedSessionVerificationFailed"));
    }

    @Test
    void deletedAndSameNamedReplacementRoleCannotAuthenticateOldSession() throws Exception {
        ValidatableResponse assumed = assume(null, false);
        Map<String, String> request = proof(field(assumed, "Credentials.AccessKeyId"), field(assumed, "Credentials.SessionToken"),
                field(assumed, "Credentials.SecretAccessKey"));
        String name = roleNames.getFirst();
        query("iam", Map.of("Action", "DeleteRole", "RoleName", name)).statusCode(200);
        given().contentType("application/json").body(request).post(BASE + "verify").then().statusCode(403);
        createRole(name);
        given().contentType("application/json").body(request).post(BASE + "verify").then().statusCode(403);
    }

    @Test
    void restrictionPresenceIsExplicitForBothInlineAndManagedRequests() {
        for (boolean managed : List.of(false, true)) {
            ValidatableResponse assumed = assume(managed ? null : "{\"Version\":\"2012-10-17\",\"Statement\":[]}", managed);
            given().filter(signed(assumed)).contentType("application/json")
                    .body(Map.of("correlationId", "restricted", "accessKeyId",
                    field(assumed, "Credentials.AccessKeyId"))).post(BASE + "lookup")
                    .then().statusCode(200).body("sessionPolicyPresent", equalTo(true));
        }
    }

    /** Only the session's own proof gets its policies, not a lookup by a management caller. */
    @Test
    void verifyNamesThePoliciesThatRestrictTheSession() throws Exception {
        String inline = "{\"Version\":\"2012-10-17\", \"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"*\"}]}";
        for (String policy : new String[] {inline, null}) {
            for (boolean managed : List.of(true, false)) {
                ValidatableResponse assumed = assume(policy, managed);
                String key = field(assumed, "Credentials.AccessKeyId");
                Map<String, Object> verified = given().contentType("application/json")
                        .body(proof(key, field(assumed, "Credentials.SessionToken"),
                                field(assumed, "Credentials.SecretAccessKey"))).post(BASE + "verify")
                        .then().statusCode(200).body("sessionPolicyPresent", equalTo(policy != null || managed))
                        .extract().as(Map.class);
                assertEquals(policy != null, verified.containsKey("sessionPolicy"));
                assertEquals(policy, verified.get("sessionPolicy"));
                assertEquals(managed ? List.of(policyArns.getLast()) : null, verified.get("sessionPolicyArns"));

                Map<String, Object> found = given().filter(signed(assumed)).contentType("application/json")
                        .body(Map.of("correlationId", "restricted", "accessKeyId", key)).post(BASE + "lookup")
                        .then().statusCode(200).extract().as(Map.class);
                assertFalse(found.containsKey("sessionPolicy") || found.containsKey("sessionPolicyArns"), found::toString);
            }
        }
    }

    /** A tag set as transitive comes along when the session assumes the next role, the other one does not. */
    @Test
    void verifyNamesTheTagsOfTheSessionAndOfTheOnesBeforeIt() throws Exception {
        assume(null, false);
        String role = "arn:aws:iam::000000000000:role/" + roleNames.getFirst();
        ValidatableResponse first = query("sts", Map.of("Action", "AssumeRole", "RoleArn", role,
                "RoleSessionName", "first", "Tags.member.1.Key", "client", "Tags.member.1.Value", "a1",
                "Tags.member.2.Key", "team", "Tags.member.2.Value", "blue",
                "TransitiveTagKeys.member.1", "client")).statusCode(200);
        ValidatableResponse second = given().formParams(Map.of("Action", "AssumeRole", "RoleArn", role,
                "RoleSessionName", "second"))
                .header("Authorization", authorization("sts", field(first, "Credentials.AccessKeyId")))
                .header("X-Amz-Security-Token", field(first, "Credentials.SessionToken")).post("/")
                .then().statusCode(200);

        for (ValidatableResponse assumed : List.of(first, second)) {
            Map<String, Object> verified = given().contentType("application/json")
                    .body(proof(field(assumed, "Credentials.AccessKeyId"), field(assumed, "Credentials.SessionToken"),
                            field(assumed, "Credentials.SecretAccessKey"))).post(BASE + "verify")
                    .then().statusCode(200).extract().as(Map.class);
            assertEquals(assumed == first ? Map.of("client", "a1", "team", "blue") : Map.of("client", "a1"),
                    verified.get("sessionTags"));
        }
    }

    @Test
    void lookupRequiresKnownSignedCredentialsEvenWhenGlobalValidationIsOff() {
        ValidatableResponse assumed = assume(null, false);
        String key = field(assumed, "Credentials.AccessKeyId");
        Map<String, String> selectors = Map.of("accessKeyId", key,
                "principalArn", field(assumed, "AssumedRoleUser.Arn"),
                "principalId", field(assumed, "AssumedRoleUser.AssumedRoleId"));
        for (Map.Entry<String, String> selector : selectors.entrySet()) {
            Map<String, String> request = Map.of("correlationId", "authentication",
                    selector.getKey(), selector.getValue());
            given().filter(signed(assumed)).contentType("application/json").body(request)
                    .post(BASE + "lookup").then().statusCode(200);
            given().contentType("application/json").body(request).post(BASE + "lookup")
                    .then().statusCode(403).header("Cache-Control", "no-store")
                    .body("code", equalTo("IssuedSessionVerificationFailed"));
            for (AwsRequestSigner caller : List.of(signed(assumed).withSecret("wrong-secret"),
                    signed(assumed).withSessionToken("wrong-token"),
                    AwsRequestSigner.signedAs("123456789012", "test", "iam"),
                    AwsRequestSigner.signedAs("test", "test", "iam"))) {
                given().filter(caller).contentType("application/json").body(request).post(BASE + "lookup")
                        .then().statusCode(403).header("Cache-Control", "no-store")
                        .body("code", equalTo("IssuedSessionVerificationFailed"));
            }
        }
    }

    @Test
    void lookupRefusesTheSeededDeployersPublishedCredential() {
        ValidatableResponse assumed = assume(null, false);
        Map<String, String> request = Map.of("correlationId", "deployer",
                "principalArn", field(assumed, "AssumedRoleUser.Arn"));
        given().filter(signed(assumed)).contentType("application/json").body(request)
                .post(BASE + "lookup").then().statusCode(200);
        assertTrue(iam.isSeededDeployerAccessKey("floci"));
        given().filter(AwsRequestSigner.signedAs("floci", "floci", "iam")).contentType("application/json")
                .body(request).post(BASE + "lookup").then().statusCode(403).header("Cache-Control", "no-store")
                .body("code", equalTo("IssuedSessionVerificationFailed"));
    }

    @Test
    void lookupRefusesASignatureThatDoesNotBindTheBody() {
        ValidatableResponse assumed = assume(null, false);
        Map<String, String> request = Map.of("correlationId", "unsigned",
                "principalArn", field(assumed, "AssumedRoleUser.Arn"));
        given().filter(signed(assumed).withUnsignedPayload()).contentType("application/json").body(request)
                .post(BASE + "lookup").then().statusCode(403).header("Cache-Control", "no-store")
                .body("code", equalTo("IssuedSessionVerificationFailed"));
        given().filter(signed(assumed)).contentType("application/json").body(request)
                .post(BASE + "lookup").then().statusCode(200);
    }

    @Test
    void lookupRefusesAPresignedRequest() throws Exception {
        ValidatableResponse assumed = assume(null, false);
        String request = "{\"correlationId\":\"presigned\",\"principalArn\":\""
                + field(assumed, "AssumedRoleUser.Arn") + "\"}";
        // A correctly presigned lookup over this exact body: query authentication would keep the URL usable for up
        // to seven days, far past the clock-skew window a header signature is held to.
        URI presigned = signed(assumed).presignedUri("POST", lookupUri,
                Map.of("X-Amz-Security-Token", field(assumed, "Credentials.SessionToken")),
                request.getBytes(StandardCharsets.UTF_8));
        given().urlEncodingEnabled(false).contentType("application/json").body(request).post(presigned)
                .then().statusCode(403).header("Cache-Control", "no-store")
                .body("code", equalTo("IssuedSessionVerificationFailed"));
        given().filter(signed(assumed)).contentType("application/json").body(request)
                .post(BASE + "lookup").then().statusCode(200);
    }

    @Test
    void aSessionOfTheAccountsRootIsRefusedEvenWithItsRealTokenAndSecret() throws Exception {
        verified(sessionToken("test"), null).statusCode(403).body("code", equalTo("IssuedSessionVerificationFailed"));
    }

    @Test
    void aUserIsVerifiedByItsOwnKeyAndByASessionOfGetSessionToken() throws Exception {
        String name = "verify-" + UUID.randomUUID();
        String arn = query("iam", Map.of("Action", "CreateUser", "UserName", name)).statusCode(200)
                .extract().path("CreateUserResponse.CreateUserResult.User.Arn");
        String id = iam.getUser(name).getUserId();
        ValidatableResponse created = query("iam", Map.of("Action", "CreateAccessKey", "UserName", name)).statusCode(200);
        String prefix = "CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.";
        String key = created.extract().path(prefix + "AccessKeyId");
        List<String> own = List.of(key, "", created.extract().path(prefix + "SecretAccessKey"));
        List<String> session = sessionToken(key);
        for (List<String> credential : List.of(own, session)) {
            Map<String, Object> identity = verified(credential, null).statusCode(200).body("kind", equalTo("USER"))
                    .body("accountId", equalTo("000000000000")).body("principalArn", equalTo(arn))
                    .body("principalId", equalTo(id)).body("sessionPolicyPresent", equalTo(false)).extract().as(Map.class);
            assertEquals(credential == session, identity.containsKey("expiresAt"));
            assertEquals(credential == session, identity.containsKey("issuedAt"));
            assertFalse(identity.containsKey("roleArn") || identity.containsKey("roleId")
                    || identity.containsKey("roleSessionName"), identity::toString);
            verified(credential, Map.of("signature", "0".repeat(64))).statusCode(403);
            verified(credential, Map.of("sessionToken", "another")).statusCode(403);
        }
        verified(session, Map.of("sessionToken", "")).statusCode(400);
        query("iam", Map.of("Action", "UpdateAccessKey", "UserName", name, "AccessKeyId", key, "Status", "Inactive"))
                .statusCode(200);
        verified(own, null).statusCode(403);
        query("iam", Map.of("Action", "DeleteAccessKey", "UserName", name, "AccessKeyId", key)).statusCode(200);
        query("iam", Map.of("Action", "DeleteUser", "UserName", name)).statusCode(200);
        verified(session, null).statusCode(403);
    }

    /** The key, the token and the secret of a session that {@code caller}'s key gets from GetSessionToken. */
    private List<String> sessionToken(String caller) {
        ValidatableResponse issued = given().header("Authorization", authorization("sts", caller))
                .formParams(Map.of("Action", "GetSessionToken")).post("/").then().statusCode(200);
        List<String> found = List.of("AccessKeyId", "SessionToken", "SecretAccessKey").stream().map(field ->
                issued.extract().<String>path("GetSessionTokenResponse.GetSessionTokenResult.Credentials." + field)).toList();
        issuedKeys.add(found.getFirst());
        return found;
    }

    private static ValidatableResponse verified(List<String> credential, Map<String, String> changed) throws Exception {
        Map<String, String> request = proof(credential.get(0), credential.get(1), credential.get(2));
        request.putAll(changed == null ? Map.of() : changed);
        return given().contentType("application/json").body(request).post(BASE + "verify").then();
    }

    private static AwsRequestSigner signed(ValidatableResponse assumed) {
        return AwsRequestSigner.signedAs(field(assumed, "Credentials.AccessKeyId"),
                field(assumed, "Credentials.SecretAccessKey"), "iam")
                .withSessionToken(field(assumed, "Credentials.SessionToken"));
    }

    private ValidatableResponse assume(String policy, boolean managed) {
        String name = "verify-" + UUID.randomUUID();
        roleNames.add(name);
        String arn = createRole(name);
        Map<String, String> params = new HashMap<>(Map.of("Action", "AssumeRole", "RoleArn", arn,
                "RoleSessionName", "integration-session"));
        if (policy != null) {
            params.put("Policy", policy);
        }
        if (managed) {
            String policyArn = query("iam", Map.of("Action", "CreatePolicy", "PolicyName", name,
                    "PolicyDocument", """
                            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"*","Resource":"*"}]}
                            """))
                    .statusCode(200).extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
            policyArns.add(policyArn);
            params.put("PolicyArns.member.1.arn", policyArn);
        }
        ValidatableResponse response = query("sts", params).statusCode(200);
        issuedKeys.add(field(response, "Credentials.AccessKeyId"));
        return response;
    }

    private String createRole(String name) {
        return query("iam", Map.of("Action", "CreateRole", "RoleName", name,
                "AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[]}"))
                .statusCode(200).extract().path("CreateRoleResponse.CreateRoleResult.Role.Arn");
    }

    private static ValidatableResponse query(String service, Map<String, String> params) {
        return given().header("Authorization", authorization(service, "test")).formParams(params)
                .post("/").then();
    }

    private static String authorization(String service, String key) {
        return "AWS4-HMAC-SHA256 Credential=" + key + "/20261008/us-east-1/" + service + "/aws4_request";
    }

    private static String field(ValidatableResponse response, String suffix) {
        return response.extract().path("AssumeRoleResponse.AssumeRoleResult." + suffix);
    }

    static Map<String, String> proof(String key, String token, String secret) throws Exception {
        String timestamp = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
                .withZone(ZoneOffset.UTC).format(Instant.now());
        String date = timestamp.substring(0, 8);
        String text = "AWS4-HMAC-SHA256\n" + timestamp + "\n" + date
                + "/us-east-1/sts/aws4_request\n" + "a".repeat(64);
        String signature = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey(secret, date, "us-east-1", "sts"), text));
        return new HashMap<>(Map.of("correlationId", "integration", "accessKeyId", key, "sessionToken", token,
                "stringToSign", text, "signature", signature));
    }
}
