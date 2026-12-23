package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.DerivedSigningKeyIntegrationTest.Session;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** With global signature validation and IAM enforcement on, the endpoint behaves the same. */
@QuarkusTest
@TestProfile(DerivedSigningKeyGlobalAuthIntegrationTest.Strict.class)
class DerivedSigningKeyGlobalAuthIntegrationTest {

    public static class Strict implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(DerivedSigningKeyIntegrationTest.enabledOverrides());
            overrides.put("floci.auth.validate-signatures", "true");
            overrides.put("floci.services.iam.enforcement-enabled", "true");
            overrides.put("floci.services.iam.derived-signing-keys.caller-roles",
                    "arn:aws:iam::000000000000:role/derive-caller-*");
            return overrides;
        }
    }

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    /** A Query call really signed with the well-known local pair, as validation now requires. */
    private static ValidatableResponse signedQuery(String service, Map<String, String> params) {
        String form = params.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
        byte[] body = form.getBytes(StandardCharsets.UTF_8);
        String type = "application/x-www-form-urlencoded";
        Map<String, String> headers = DerivedSigningKeyTestSigner.sign("localhost:" + RestAssured.port, "/", body, type,
                "test", "test", null, "us-east-1", service, Instant.now());
        RequestSpecification spec = given().config(RestAssuredConfig.config().encoderConfig(
                EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .contentType(type).body(form);
        headers.forEach((name, value) -> {
            if (!name.equalsIgnoreCase("Host") && !name.equalsIgnoreCase("Content-Type")) {
                spec.header(name, value);
            }
        });
        return spec.post("/").then();
    }

    private static Session assume(String role) {
        String arn = signedQuery("iam", Map.of("Action", "CreateRole", "RoleName", role,
                        "AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":"
                                + "\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
                                + "\"Action\":\"sts:AssumeRole\"}]}"))
                .statusCode(200).extract().path("CreateRoleResponse.CreateRoleResult.Role.Arn");
        ValidatableResponse assumed = signedQuery("sts", Map.of("Action", "AssumeRole",
                "RoleArn", arn, "RoleSessionName", "strict-session")).statusCode(200);
        String prefix = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        return new Session(assumed.extract().path(prefix + "AccessKeyId"),
                assumed.extract().path(prefix + "SecretAccessKey"), assumed.extract().path(prefix + "SessionToken"), role);
    }

    private static void deleteRole(Session session) {
        signedQuery("iam", Map.of("Action", "DeleteRole", "RoleName", session.roleName()));
    }

    /** A request for {@code session}'s key, signed by {@code caller} with {@code token} in it. */
    private static ValidatableResponse deriveAs(Session caller, String token, Session session) throws Exception {
        byte[] body = JSON.writeValueAsBytes(
                DerivedSigningKeyIntegrationTest.request(session.key(), session.token(), "signing"));
        return DerivedSigningKeyIntegrationTest.post(body, DerivedSigningKeyIntegrationTest.signAs(caller.key(),
                caller.secret(), token, "floci", body)).then();
    }

    @Test
    void theCallerStillGetsAKeyAndOthersAreStillRefused() throws Exception {
        Session session = assume("strict-" + UUID.randomUUID());
        try {
            DerivedSigningKeyIntegrationTest.derive(DerivedSigningKeyIntegrationTest.request(session.key(),
                    session.token(), "signing")).then().statusCode(200).body("credentialKind", equalTo("ASSUMED_ROLE"));
            deriveAs(new Session("test", "test", null, null), null, session).statusCode(403)
                    .body("code", equalTo("DerivedSigningKeyCallerRefused"));
            byte[] body = JSON.writeValueAsBytes(
                    DerivedSigningKeyIntegrationTest.request(session.key(), session.token(), "signing"));
            DerivedSigningKeyIntegrationTest.post(body, Map.of()).then().statusCode(403)
                    .body("derivedKey", nullValue());
            // Ordinary AWS calls are unchanged: a correctly signed one still works.
            signedQuery("sts", Map.of("Action", "GetCallerIdentity")).statusCode(200);
        } finally {
            deleteRole(session);
        }
    }

    /** No IAM policy grants the call: the setting that names the role does. */
    @Test
    void aSessionOfACallerRoleGetsTheKeyOfAnotherSession() throws Exception {
        Session caller = assume("derive-caller-" + UUID.randomUUID());
        Session session = assume("strict-" + UUID.randomUUID());
        try {
            String key = deriveAs(caller, caller.token(), session).statusCode(200).extract().path("derivedKey");
            assertArrayEquals(SigV4RequestValidator.deriveSigningKey(session.secret(),
                            DerivedSigningKeyIntegrationTest.today(), "us-east-1", DerivedSigningKeyIntegrationTest.SERVICE),
                    Base64.getDecoder().decode(key));
            deriveAs(caller, null, session).statusCode(403).body("derivedKey", nullValue());
            // The other session's role is no caller, and the caller's own ends with its role.
            deriveAs(session, session.token(), session).statusCode(403)
                    .body("code", equalTo("DerivedSigningKeyCallerRefused"));
            signedQuery("iam", Map.of("Action", "DeleteRole", "RoleName", caller.roleName())).statusCode(200);
            deriveAs(caller, caller.token(), session).statusCode(403).body("derivedKey", nullValue());
        } finally {
            deleteRole(caller);
            deleteRole(session);
        }
    }
}
