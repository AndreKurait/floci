package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.rolesanywhere.RolesAnywhereTestPki.Identity;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code CreateSession} over HTTP, signed with X.509 keys, in an account other than the default one and with signature
 * validation and IAM enforcement on: the credentials it returns are used on other services, where the role's policy and
 * the profile's session policy decide what they may do.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class RolesAnywhereCreateSessionIntegrationTest {

    private static final String ACCOUNT = "741686000098";
    private static final String REGION = "us-east-1";
    private static final String ALLOW_ALL = EnforcementFixtures.policyOf(
            EnforcementFixtures.statement("Allow", "*", "*"));
    private static final String NOT_MALLORY =
            "\"Condition\":{\"StringNotEquals\":{\"%s:SourceIdentity\":\"CN=mallory\"}}";
    private static final String IS_ALICE =
            "\"Condition\":{\"StringEquals\":{\"%s:SourceIdentity\":\"CN=alice\"}}";

    private static final String SUBJECT_TAG = "aws:PrincipalTag/x509Subject/CN";

    private final Identity authority = RolesAnywhereTestPki.authority("CN=Integration CA");
    private final Identity alice = RolesAnywhereTestPki.endEntity(authority, "CN=alice");
    private final Identity bob = RolesAnywhereTestPki.endEntity(authority, "CN=bob");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    IamService iam;

    @Inject
    ObjectMapper mapper;

    @Inject
    Clock clock;

    private HttpClient http;
    private AccessKey admin;
    private String anchorArn;
    private String roleArn;
    private String profileArn;

    @BeforeEach
    void setUp() throws Exception {
        http = HttpClient.newHttpClient();
        admin = SignedIamUsers.createUser(iam, cleanup, ACCOUNT, EnforcementFixtures.uniqueName("ra-admin"),
                "admin", ALLOW_ALL);

        ObjectNode anchor = mapper.createObjectNode().put("name", "anchor").put("enabled", true);
        anchor.putObject("source").put("sourceType", "CERTIFICATE_BUNDLE").putObject("sourceData")
                .put("x509CertificateData", authority.pem());
        JsonPath createdAnchor = control("POST", "/trustanchors", anchor.toString()).then().statusCode(201)
                .extract().jsonPath();
        anchorArn = createdAnchor.getString("trustAnchor.trustAnchorArn");
        cleanup.register(() -> control("DELETE",
                "/trustanchor/" + createdAnchor.getString("trustAnchor.trustAnchorId"), null));

        roleArn = createRole(EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Action":["ssm:GetParameter","ssm:PutParameter"],"Resource":"*"}"""));

        profileArn = createProfile(mapper.createObjectNode().put("sessionPolicy", EnforcementFixtures.policyOf(
                EnforcementFixtures.statement("Allow", "ssm:GetParameter", "*"))));
    }

    @AfterEach
    void closeClient() {
        http.close();
    }

    @Test
    void credentialsWorkOnOtherServicesWithinTheRoleAndTheProfile() throws Exception {
        String parameter = "/ra/" + EnforcementFixtures.uniqueName("parameter");
        ssm(admin(), "PutParameter", "{\"Name\":\"" + parameter + "\",\"Value\":\"v\",\"Type\":\"String\"}")
                .then().statusCode(200);
        cleanup.register(() -> ssm(admin(), "DeleteParameter", "{\"Name\":\"" + parameter + "\"}"));

        HttpResponse<String> response = createSession(alice, "{\"durationSeconds\":900}");
        assertEquals(201, response.statusCode(), response.body());
        JsonPath created = JsonPath.from(response.body());
        String serial = alice.certificate().getSerialNumber().toString(16);
        String sessionArn = "arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleArn.substring(roleArn.indexOf('/') + 1)
                + "/" + serial;
        assertEquals(1, created.getList("credentialSet").size());
        assertEquals(sessionArn, created.getString("credentialSet[0].assumedRoleUser.arn"));
        assertEquals(roleArn, created.getString("credentialSet[0].roleArn"));
        assertNull(created.getString("credentialSet[0].sourceIdentity"));
        assertTrue(created.getInt("credentialSet[0].packedPolicySize") > 0);
        assertTrue(Instant.parse(created.getString("credentialSet[0].credentials.expiration"))
                .isAfter(clock.instant()));

        SignedRestRequests.query(baseUri, signer(created, "sts"), "GetCallerIdentity", "2011-06-15", Map.of())
                .then().statusCode(200).body(containsString("<Arn>" + sessionArn + "</Arn>"));
        ssm(signer(created, "ssm"), "GetParameter", "{\"Name\":\"" + parameter + "\"}")
                .then().statusCode(200).body("Parameter.Value", equalTo("v"));
        ssm(signer(created, "ssm"), "PutParameter", "{\"Name\":\"" + parameter
                + "\",\"Value\":\"w\",\"Type\":\"String\",\"Overwrite\":true}").then().statusCode(400)
                .body("__type", containsString("AccessDenied"));

        String subjectId = created.getString("subjectArn").substring(
                created.getString("subjectArn").lastIndexOf('/') + 1);
        control("GET", "/subject/" + subjectId, null).then().statusCode(200)
                .body("subject.x509Subject", equalTo("CN=alice"))
                .body("subject.credentials[0].serialNumber",
                        equalTo(alice.certificate().getSerialNumber().toString()))
                .body("subject.credentials[0].failed", equalTo(false));
    }

    @Test
    void revocationFollowsTheStateOfTheCrl() throws Exception {
        assertEquals(201, createSession(alice, "{}").statusCode());

        ObjectNode crl = mapper.createObjectNode().put("name", "crl").put("enabled", true)
                .put("crlData", Base64.getEncoder().encodeToString(
                        RolesAnywhereTestPki.crl(authority, authority, alice.certificate())))
                .put("trustAnchorArn", anchorArn);
        String crlId = control("POST", "/crls", crl.toString()).then().statusCode(201)
                .extract().path("crl.crlId");
        cleanup.register(() -> control("DELETE", "/crl/" + crlId, null));

        HttpResponse<String> revoked = createSession(alice, "{}");
        assertEquals(403, revoked.statusCode());
        assertTrue(revoked.headers().firstValue("X-Amzn-Errortype").orElse("").startsWith("AccessDeniedException"),
                revoked.headers().map().toString());
        assertEquals("Certificate revoked", JsonPath.from(revoked.body()).getString("message"));
        assertEquals(201, createSession(bob, "{}").statusCode());

        control("POST", "/crl/" + crlId + "/disable", "").then().statusCode(200);
        assertEquals(201, createSession(alice, "{}").statusCode());
    }

    @Test
    void aSourceIdentityOfTheSessionAndOfOneItAssumesIsNotDecided() throws Exception {
        String readIfNotMallory = allow("ssm:DescribeParameters", NOT_MALLORY.formatted("aws"));
        String readUnlessAlice = EnforcementFixtures.policyOf(
                EnforcementFixtures.statement("Allow", "ssm:DescribeParameters", "*")
                        + ",{\"Effect\":\"Deny\",\"Action\":\"ssm:DescribeParameters\",\"Resource\":\"*\","
                        + IS_ALICE.formatted("aws") + "}");
        String setsIdentity = "[\"sts:AssumeRole\",\"sts:SetSourceIdentity\"]";
        String trust = trustOfAccount(setsIdentity, "");

        assertReads(false, sessionOf(createRole(readIfNotMallory)));
        assertReads(false, sessionOf(createRole(readUnlessAlice)));
        JsonPath session = sessionOf(createRole(ALLOW_ALL));
        assertReads(true, session);

        assertReads(true, assumed(session, createRole(ALLOW_ALL, trust), Map.of(), null));
        assertReads(false, assumed(session, createRole(readIfNotMallory, trust), Map.of(), null));
        assertReads(false, assumed(session, createRole(readUnlessAlice, trust), Map.of(), null));
        assumed(session, createRole(ALLOW_ALL, trustOfAccount("\"sts:AssumeRole\"", "")), Map.of(), "AccessDenied");
        String trustIfNotMallory = trustOfAccount(setsIdentity, "," + NOT_MALLORY.formatted("sts"));
        assumed(session, createRole(ALLOW_ALL, trustIfNotMallory), Map.of(), "AccessDenied");
        assumed(session, createRole(ALLOW_ALL, trust), Map.of("SourceIdentity", "CN=mallory"), "ValidationError");
        assumed(sessionOf(createRole(allow("sts:*", NOT_MALLORY.formatted("sts")))),
                createRole(ALLOW_ALL, trust), Map.of(), "AccessDenied");
    }

    @Test
    void aTagOfTheCertificateIsNotDecidedForTheSessionAlone() throws Exception {
        String notMallory = allow("ssm:DescribeParameters", on("StringNotEquals", SUBJECT_TAG, "mallory"));
        assertReads(false, sessionOf(createRole(notMallory)));
        assertReads(false, sessionOf(createRole(allow("ssm:DescribeParameters",
                on("StringNotEqualsIfExists", SUBJECT_TAG, "mallory")))));
        assertReads(false, sessionOf(createRole(allowUnless(on("StringEquals", SUBJECT_TAG, "alice")))));

        JsonPath session = sessionOf(createRole(ALLOW_ALL));
        assertReads(true, session);
        String trust = trustOfAccount("[\"sts:AssumeRole\",\"sts:SetSourceIdentity\"]", "");
        assertReads(true, assumed(session, createRole(notMallory, trust), Map.of(), null));

        String tagged = createRole(allow("ssm:DescribeParameters", on("StringEquals", "aws:PrincipalTag/team", "ra")));
        assertReads(false, sessionOf(tagged));
        String name = tagged.substring(tagged.indexOf('/') + 1);
        RequestScopes.runAs(ACCOUNT, () -> iam.tagRole(name, Map.of("team", "ra")));
        assertReads(true, sessionOf(tagged));
    }

    @Test
    void aBucketPolicyDeniesTheSessionByATagOfTheCertificate() throws Exception {
        String bucket = EnforcementFixtures.uniqueName("ra-bucket");
        s3(admin("s3"), "PUT", "/" + bucket, null).then().statusCode(200);
        cleanup.register(() -> s3(admin("s3"), "DELETE", "/" + bucket, null));
        JsonPath session = sessionOf(createRole(ALLOW_ALL));
        s3(signer(session, "s3"), "GET", "/" + bucket, null).then().statusCode(200);

        s3(admin("s3"), "PUT", "/" + bucket + "?policy", EnforcementFixtures.policyOf(
                "{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"s3:ListBucket\",\"Resource\":\"arn:aws:s3:::"
                        + bucket + "\"," + on("StringEquals", SUBJECT_TAG, "alice") + "}")).then().statusCode(200);
        cleanup.register(() -> s3(admin("s3"), "DELETE", "/" + bucket + "?policy", null));

        s3(signer(session, "s3"), "GET", "/" + bucket, null).then().statusCode(403);
        s3(admin("s3"), "GET", "/" + bucket, null).then().statusCode(200);
    }

    @Test
    void theOriginIdentityOfAProfileThatPropagatesItIsNotDecidedInItsAccount() throws Exception {
        String policy = allowUnless(on("StringEquals", "aws:OriginIdentity/Subject", "alice"));
        assertReads(true, sessionOf(createRole(policy)));

        ObjectNode propagating = mapper.createObjectNode();
        propagating.putObject("tipConfiguration").put("status", "ENABLED");
        assertReads(false, sessionOf(createRole(policy), propagating));
        JsonPath session = sessionOf(createRole(ALLOW_ALL), propagating);
        assertReads(true, session);
        String trust = trustOfAccount("[\"sts:AssumeRole\",\"sts:SetSourceIdentity\"]", "");
        assertReads(false, assumed(session, createRole(policy, trust), Map.of(), null));
    }

    @Test
    void onlyAnX509SignatureCreatesASession() throws Exception {
        control("POST", "/sessions?" + RolesAnywhereTestPki.queryString(query()), "{}").then().statusCode(403)
                .body(containsString("signed with an X.509 certificate"));

        Map<String, String> tampered = new HashMap<>(sign(alice, query(), "{}"));
        tampered.put("authorization", tampered.get("authorization").replace("/" + REGION + "/", "/eu-west-1/"));
        assertEquals(403, post(tampered, query(), "{}").statusCode());
    }

    @Test
    void anX509SignatureAuthorizesNoControlPlaneCall() {
        Map<String, String> headers = new HashMap<>(sign(alice, Map.of(), ""));
        headers.remove("host");

        given().headers(headers).when().get("/trustanchors").then().statusCode(400)
                .body("__type", equalTo("IncompleteSignatureException"));
        given().headers(headers).body("{}").when().post("/trustanchors").then().statusCode(400)
                .body("__type", equalTo("IncompleteSignatureException"));
    }

    private static String allow(String action, String condition) {
        return EnforcementFixtures.policyOf("{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"*\"," + condition + "}");
    }

    private static String allowUnless(String condition) {
        return EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "ssm:DescribeParameters", "*")
                + ",{\"Effect\":\"Deny\",\"Action\":\"ssm:DescribeParameters\",\"Resource\":\"*\"," + condition + "}");
    }

    private static String on(String operator, String key, String value) {
        return "\"Condition\":" + EnforcementFixtures.condition(operator, key, value);
    }

    private static String trustOfAccount(String actions, String condition) {
        return EnforcementFixtures.policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + ACCOUNT
                + "\"},\"Action\":" + actions + condition + "}");
    }

    /** A session of alice's as {@code role}, which a profile of its own lists. */
    private JsonPath sessionOf(String role) throws Exception {
        return sessionOf(role, mapper.createObjectNode());
    }

    private JsonPath sessionOf(String role, ObjectNode profile) throws Exception {
        roleArn = role;
        profileArn = createProfile(profile);
        HttpResponse<String> created = createSession(alice, "{}");
        assertEquals(201, created.statusCode(), created.body());
        return JsonPath.from(created.body());
    }

    /** The credentials of {@code role} that {@code session} gets, in the form CreateSession answers, or its refusal. */
    private JsonPath assumed(JsonPath session, String role, Map<String, String> more, String refusal) throws Exception {
        Map<String, String> request = new HashMap<>(more);
        request.put("RoleArn", role);
        request.put("RoleSessionName", "chained");
        ValidatableResponse answer = SignedRestRequests.query(baseUri, signer(session, "sts"), "AssumeRole",
                "2011-06-15", request).then();
        if (refusal != null) {
            answer.body("ErrorResponse.Error.Code", equalTo(refusal));
            return null;
        }
        XmlPath created = answer.statusCode(200).extract().xmlPath();
        String credentials = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        assertEquals("", created.getString("AssumeRoleResponse.AssumeRoleResult.SourceIdentity"));
        ObjectNode as = mapper.createObjectNode();
        as.putArray("credentialSet").addObject().putObject("credentials")
                .put("accessKeyId", created.getString(credentials + "AccessKeyId"))
                .put("secretAccessKey", created.getString(credentials + "SecretAccessKey"))
                .put("sessionToken", created.getString(credentials + "SessionToken"));
        return JsonPath.from(as.toString());
    }

    private static void assertReads(boolean allowed, JsonPath session) {
        ValidatableResponse answer = ssm(signer(session, "ssm"), "DescribeParameters", "{}").then();
        if (allowed) {
            answer.statusCode(200);
        } else {
            answer.statusCode(400).body("__type", containsString("AccessDenied"));
        }
    }

    private String createProfile(ObjectNode profile) {
        profile.put("name", "profile").put("enabled", true).putArray("roleArns").add(roleArn);
        JsonPath created = control("POST", "/profiles", profile.toString()).then().statusCode(201)
                .extract().jsonPath();
        cleanup.register(() -> control("DELETE", "/profile/" + created.getString("profile.profileId"), null));
        return created.getString("profile.profileArn");
    }

    private String createRole(String policy) {
        return createRole(policy, RolesAnywhereTestPki.trustPolicyOn("ArnEquals", "aws:SourceArn", anchorArn));
    }

    private String createRole(String policy, String trust) {
        String name = EnforcementFixtures.uniqueName("ra-role");
        RequestScopes.runAs(ACCOUNT, () -> iam.createRole(name, "/", trust, null, 3600, Map.of()));
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, () -> iam.deleteRole(name)));
        RequestScopes.runAs(ACCOUNT, () -> iam.putRolePolicy(name, "p", policy));
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, () -> iam.deleteRolePolicy(name, "p")));
        return "arn:aws:iam::" + ACCOUNT + ":role/" + name;
    }

    private Map<String, String> query() {
        return Map.of("trustAnchorArn", anchorArn, "profileArn", profileArn, "roleArn", roleArn);
    }

    private HttpResponse<String> createSession(Identity identity, String body) throws Exception {
        return post(sign(identity, query(), body), query(), body);
    }

    private Map<String, String> sign(Identity identity, Map<String, String> query, String body) {
        return RolesAnywhereTestPki.sign(identity, baseUri.getAuthority(), REGION, query,
                body.getBytes(StandardCharsets.UTF_8), Instant.now());
    }

    private HttpResponse<String> post(Map<String, String> headers, Map<String, String> query, String body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://" + baseUri.getAuthority() + "/sessions?" + RolesAnywhereTestPki.queryString(query)))
                .version(HttpClient.Version.HTTP_1_1)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach((name, value) -> {
            if (!"host".equals(name)) {
                request.header(name, value);
            }
        });
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private AwsRequestSigner admin() {
        return admin("ssm");
    }

    private AwsRequestSigner admin(String service) {
        return AwsRequestSigner.signedAs(admin.getAccessKeyId(), admin.getSecretAccessKey(), service);
    }

    private Response s3(AwsRequestSigner signer, String method, String path, String body) {
        try {
            return SignedRestRequests.send(baseUri, signer, method, path, body, "application/json",
                    Map.of("x-amz-content-sha256", "UNSIGNED-PAYLOAD"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Response control(String method, String path, String body) {
        try {
            return SignedRestRequests.send(baseUri, AwsRequestSigner.signedAs(admin.getAccessKeyId(),
                    admin.getSecretAccessKey(), "rolesanywhere"), method, path, body, "application/json");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Response ssm(AwsRequestSigner signer, String action, String body) {
        return given().filter(signer).header("X-Amz-Target", "AmazonSSM." + action)
                .contentType("application/x-amz-json-1.1").body(body).post("/");
    }

    private static AwsRequestSigner signer(JsonPath created, String service) {
        String credentials = "credentialSet[0].credentials.";
        return AwsRequestSigner.signedAs(created.getString(credentials + "accessKeyId"),
                        created.getString(credentials + "secretAccessKey"), service)
                .withSessionToken(created.getString(credentials + "sessionToken"));
    }
}
