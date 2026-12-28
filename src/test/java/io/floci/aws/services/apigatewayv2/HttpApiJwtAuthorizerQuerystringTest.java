package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * Regression test: HTTP API (v2) JWT authorizers support {@code $request.querystring.*}
 * identity sources, not just {@code $request.header.*} — a template/API call configuring
 * a query-string token source must not 401 a request carrying a valid token there.
 *
 * <p>Tokens here are real RS256-signed JWTs verified against a local fixture server serving
 * {@code /.well-known/openid-configuration} and a JWKS document — {@code JwtSignatureVerifier}
 * checks every JWT authorizer's token against its issuer's real published keys (the same as real
 * API Gateway), so an unsigned or wrongly-signed token is correctly rejected regardless of which
 * identity source carried it.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HttpApiJwtAuthorizerQuerystringTest {

    private static String httpApiId;
    private static String integrationId;
    private static String routeId;
    private static String authorizerId;

    private static HttpServer issuerServer;
    private static String ISSUER;
    private static final String AUDIENCE = "my-client-id";
    private static final String KEY_ID = "test-key-1";

    private static RSAPrivateKey privateKey;
    private static RSAPublicKey publicKey;
    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();

    @BeforeAll
    static void startIssuerServer() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        privateKey = (RSAPrivateKey) pair.getPrivate();
        publicKey = (RSAPublicKey) pair.getPublic();

        issuerServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ISSUER = "http://127.0.0.1:" + issuerServer.getAddress().getPort();

        issuerServer.createContext("/.well-known/openid-configuration", exchange -> {
            String body = "{\"issuer\":\"" + ISSUER + "\",\"jwks_uri\":\"" + ISSUER + "/jwks\"}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        issuerServer.createContext("/jwks", exchange -> {
            String n = base64UrlUnsigned(publicKey.getModulus());
            String e = base64UrlUnsigned(publicKey.getPublicExponent());
            String body = "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"" + KEY_ID + "\",\"alg\":\"RS256\","
                    + "\"use\":\"sig\",\"n\":\"" + n + "\",\"e\":\"" + e + "\"}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        issuerServer.start();
    }

    @AfterAll
    static void stopIssuerServer() {
        if (issuerServer != null) {
            issuerServer.stop(0);
        }
    }

    @Test
    @Order(1)
    void setup() {
        httpApiId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"http-v2-jwt-querystring-test","protocolType":"HTTP"}
                        """)
                .when().post("/v2/apis")
                .then()
                .statusCode(201)
                .body("apiId", notNullValue())
                .extract().path("apiId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"stageName":"test"}
                        """)
                .when().post("/v2/apis/" + httpApiId + "/stages")
                .then()
                .statusCode(201);

        integrationId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"integrationType":"HTTP_PROXY","integrationUri":"https://backend.example.com","payloadFormatVersion":"1.0"}
                        """)
                .when().post("/v2/apis/" + httpApiId + "/integrations")
                .then()
                .statusCode(201)
                .extract().path("integrationId");

        routeId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"routeKey":"GET /hello","target":"integrations/%s"}
                        """.formatted(integrationId))
                .when().post("/v2/apis/" + httpApiId + "/routes")
                .then()
                .statusCode(201)
                .extract().path("routeId");

        authorizerId = given()
                .contentType(ContentType.JSON)
                .body("""
                        {"name":"jwt-querystring-auth","authorizerType":"JWT",\
                        "identitySource":"$request.querystring.token",\
                        "jwtConfiguration":{"audience":["%s"],"issuer":"%s"}}
                        """.formatted(AUDIENCE, ISSUER))
                .when().post("/v2/apis/" + httpApiId + "/authorizers")
                .then().statusCode(201)
                .extract().path("authorizerId");

        given()
                .contentType(ContentType.JSON)
                .body("""
                        {"authorizationType":"JWT","authorizerId":"%s"}
                        """.formatted(authorizerId))
                .when().patch("/v2/apis/" + httpApiId + "/routes/" + routeId)
                .then().statusCode(200);
    }

    @Test
    @Order(10)
    void requestWithValidTokenInQueryStringIsAuthorized() throws Exception {
        // The integration target isn't a real reachable backend, so a successful proxy
        // round-trip isn't asserted here — only that the request got past the authorizer.
        // Before the fix, an invalid/missing token (or a source type extractToken can't read)
        // 401s before ever reaching the integration; getting a 502 (backend unreachable) rather
        // than a 401 proves the querystring token was actually extracted, signature-verified,
        // and accepted.
        String token = signedJwt(ISSUER, AUDIENCE);

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(502);
    }

    @Test
    @Order(20)
    void requestWithNoTokenAnywhereIsUnauthorized() {
        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello")
                .then().statusCode(401);
    }

    @Test
    @Order(30)
    void requestWithValidTokenOnlyInHeaderIsUnauthorizedWhenSourceIsQuerystring() throws Exception {
        // The authorizer's IdentitySource is $request.querystring.token, not a header — a
        // token presented via Authorization must not satisfy an identity source it wasn't
        // configured for.
        String token = signedJwt(ISSUER, AUDIENCE);

        given()
                .header("Authorization", "Bearer " + token)
                .when().get("/execute-api/" + httpApiId + "/test/hello")
                .then().statusCode(401);
    }

    @Test
    @Order(40)
    void requestWithForgedSignatureInQueryStringIsUnauthorized() throws Exception {
        // Same kid, same claims, but signed with an unrelated keypair — this must not verify
        // against the issuer's real published key.
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        RSAPrivateKey forgedKey = (RSAPrivateKey) gen.generateKeyPair().getPrivate();
        String token = signedJwt(ISSUER, AUDIENCE, forgedKey);

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(401);
    }

    @Test
    @Order(50)
    void requestWithValidSignatureButExpiredTokenIsUnauthorized() throws Exception {
        // Signature verification (checked first) passes here - this exercises the exp check
        // that runs afterward, which a change to the check ordering could otherwise silently
        // skip without any test catching it.
        String token = signedJwt(ISSUER, AUDIENCE, privateKey, 1L); // epoch second 1: long expired

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(401);
    }

    @Test
    @Order(55)
    void requestWithValidSignatureButNoExpIsUnauthorized() throws Exception {
        // The guide requires exp to be after the current time, so a token that carries none is not one
        // the authorizer may admit.
        String token = signedJwt(ISSUER, AUDIENCE, privateKey, null);

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(401)
                .body("message", equalTo("Unauthorized"));
    }

    @Test
    @Order(56)
    void requestWithValidSignatureButAZeroExpIsUnauthorized() throws Exception {
        String token = signedJwt(ISSUER, AUDIENCE, privateKey, 0L);

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(401)
                .body("message", equalTo("Unauthorized"));
    }

    @Test
    @Order(57)
    void requestWithValidSignatureButNotBeforeInTheFutureIsUnauthorized() throws Exception {
        // The guide requires nbf to be before the current time, so a token not yet valid is refused.
        String token = signedJwt(ISSUER, AUDIENCE, privateKey, 9999999999L, epochSecondsNow() + 3600, null);

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(401)
                .body("message", equalTo("Unauthorized"));
    }

    @Test
    @Order(58)
    void requestWithValidSignatureButIssuedInTheFutureIsUnauthorized() throws Exception {
        // The guide requires iat to be before the current time, so a token claiming a later issue time is refused.
        String token = signedJwt(ISSUER, AUDIENCE, privateKey, 9999999999L, null, epochSecondsNow() + 3600);

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(401)
                .body("message", equalTo("Unauthorized"));
    }

    @Test
    @Order(59)
    void requestWithValidSignatureAndPastNbfAndIatIsAuthorized() throws Exception {
        String token = signedJwt(ISSUER, AUDIENCE, privateKey, 9999999999L, epochSecondsNow() - 60,
                epochSecondsNow() - 60);

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(502);
    }

    @Test
    @Order(61)
    void requestWithNbfOrIatThatIsNotANumberIsUnauthorized() throws Exception {
        // A claim that is present but is no NumericDate is not absent: the token is refused, as an unreadable one is.
        for (String claim : List.of("\"nbf\":null", "\"nbf\":\"soon\"", "\"iat\":null", "\"iat\":\"now\"")) {
            String token = signedJwtWithRaw(ISSUER, AUDIENCE, privateKey, 9999999999L, claim);

            given()
                    .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                    .then().statusCode(401)
                    .body("message", equalTo("Unauthorized"));
        }
    }

    @Test
    @Order(62)
    void requestWithFractionalNbfAndIatIsReadNotTakenForZero() throws Exception {
        // A NumericDate may carry a fraction. A past fraction is read as the second it falls in and admitted; a future
        // one is read as well and refused, not taken for 0, which would be admitted for ever.
        String fractionalPast = signedJwtWithRaw(ISSUER, AUDIENCE, privateKey, 9999999999L,
                "\"nbf\":" + (epochSecondsNow() - 60) + ".5,\"iat\":" + (epochSecondsNow() - 60) + ".5");
        String fractionalFuture = signedJwtWithRaw(ISSUER, AUDIENCE, privateKey, 9999999999L,
                "\"nbf\":" + (epochSecondsNow() + 3600) + ".5");

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + fractionalPast)
                .then().statusCode(502);
        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + fractionalFuture)
                .then().statusCode(401)
                .body("message", equalTo("Unauthorized"));
    }

    @Test
    @Order(60)
    void requestWithValidSignatureButWrongAudienceIsUnauthorized() throws Exception {
        // Same: signature is genuinely valid, only the aud claim is wrong, isolating the
        // audience check from the signature check that now runs ahead of it.
        String token = signedJwt(ISSUER, "someone-elses-client-id");

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(401);
    }

    @Test
    @Order(70)
    void anAuthorizerWithoutAnAudienceAdmitsNoToken() throws Exception {
        // JWTConfiguration's audience: "A valid JWT must provide an aud that matches at least one entry in this list."
        String token = signedJwt(ISSUER, AUDIENCE);
        for (String audience : List.of("\"audience\":[],", "")) {
            setJwtConfiguration(audience);

            given()
                    .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                    .then().statusCode(401)
                    .body("message", equalTo("Unauthorized"));
        }

        setJwtConfiguration("\"audience\":[\"" + AUDIENCE + "\"],");

        given()
                .when().get("/execute-api/" + httpApiId + "/test/hello?token=" + token)
                .then().statusCode(502);
    }

    /** Gives the authorizer the test issuer and {@code audience}, a member of the JSON object with its comma. */
    private static void setJwtConfiguration(String audience) {
        given()
                .contentType(ContentType.JSON)
                .body("{\"jwtConfiguration\":{" + audience + "\"issuer\":\"" + ISSUER + "\"}}")
                .when().patch("/v2/apis/" + httpApiId + "/authorizers/" + authorizerId)
                .then().statusCode(200);
    }

    private static String signedJwt(String issuer, String audience) throws Exception {
        return signedJwt(issuer, audience, privateKey, 9999999999L);
    }

    private static String signedJwt(String issuer, String audience, RSAPrivateKey signingKey) throws Exception {
        return signedJwt(issuer, audience, signingKey, 9999999999L);
    }

    private static String signedJwt(String issuer, String audience, RSAPrivateKey signingKey, Long exp)
            throws Exception {
        return signedJwt(issuer, audience, signingKey, exp, null, null);
    }

    /** A token whose payload holds iss, aud and exp, then {@code extra} as more members of the JSON object. */
    private static String signedJwtWithRaw(String issuer, String audience, RSAPrivateKey signingKey, long exp,
                                           String extra) throws Exception {
        String payload = "{\"iss\":\"" + issuer + "\",\"aud\":\"" + audience + "\",\"exp\":" + exp + ","
                + extra + "}";
        return compact(payload, signingKey);
    }

    private static String signedJwt(String issuer, String audience, RSAPrivateKey signingKey, Long exp, Long nbf,
                                    Long iat) throws Exception {
        ObjectNode payload = OBJECT_MAPPER.createObjectNode();
        payload.put("iss", issuer);
        payload.put("aud", audience);
        if (exp != null) {
            payload.put("exp", exp);
        }
        if (nbf != null) {
            payload.put("nbf", nbf);
        }
        if (iat != null) {
            payload.put("iat", iat);
        }

        return compact(payload.toString(), signingKey);
    }

    /** The JWT of {@code payload}, a JSON object, signed with RS256 under the test key id. */
    private static String compact(String payload, RSAPrivateKey signingKey) throws Exception {
        ObjectNode header = OBJECT_MAPPER.createObjectNode();
        header.put("alg", "RS256");
        header.put("typ", "JWT");
        header.put("kid", KEY_ID);

        String signingInput = base64Url(header.toString()) + "." + base64Url(payload);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signingKey);
        signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
        String encodedSignature = Base64Url.encode(signature.sign());

        return signingInput + "." + encodedSignature;
    }

    private static long epochSecondsNow() {
        return System.currentTimeMillis() / 1000;
    }

    private static String base64Url(String json) {
        return Base64Url.encode(json);
    }

    private static String base64UrlUnsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64Url.encode(bytes);
    }
}
