package io.floci.aws.services.elbv2;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.Gateway;
import io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.Reply;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AuthenticateCognitoActionConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.encode;
import static io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.query;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A rule with an authenticate-cognito action signs the caller in through Floci's own Cognito
 * sign-in page and token endpoint: the redirect names the pool's authorization endpoint, the
 * hosted form takes the user's password, and the code it hands back at the callback becomes a
 * session whose identity reaches the target.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
@ResourceLock(ParallelLocks.PORTS)
class ElbV2AuthenticateCognitoIntegrationTest {
    private static final Pattern HIDDEN_FIELD = Pattern.compile("<input type=\"hidden\" name=\"([^\"]*)\" value=\"([^\"]*)\">");
    private static final Pattern FORM_ACTION = Pattern.compile("<form method=\"post\" action=\"([^\"]*)\">");
    private static final String SESSION_COOKIE = "AWSELBAuthSessionCookie-0";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String OWNER = "000000000000";
    private static final String PASSWORD = "Alb-Sign1n-Pass!";
    private static final String EMAIL = "alice@example.test";
    private static final List<Gateway> CREATED = new ArrayList<>();
    private static HttpServer target;

    @Inject
    AcmService acmService;

    @Inject
    ElbV2Authentication authentication;

    @ConfigProperty(name = "floci.tls.https-port")
    int port;

    @BeforeAll
    static void startTarget() throws IOException {
        RestAssuredJsonUtils.configureAwsContentTypes();
        target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/", exchange -> {
            ElbV2AuthenticateTestSupport.echoHeaders(exchange);
        });
        target.start();
    }

    @AfterAll
    static void stopTarget() {
        target.stop(0);
    }

    @AfterEach
    void deleteGateways() {
        ElbV2AuthenticateTestSupport.delete(CREATED);
        CREATED.clear();
    }

    @Test
    void aUserSignedInAtTheCognitoHostedFormReachesTheTargetWithTheirIdentity() throws Exception {
        Gateway gateway = gateway("cognito-signin");
        Reply redirect = send(gateway, "/app/page?x=1");
        assertEquals(302, redirect.status());
        assertTrue(URI.create(redirect.header("location")).getPath().endsWith("/oauth2/authorize"));

        String callback = signInAtTheHostedForm(redirect);
        Reply back = send(gateway, callback, "Cookie: AWSALBAuthNonce=" + redirect.cookie("AWSALBAuthNonce"));

        assertEquals(302, back.status());
        assertEquals("https://" + gateway.dns() + "/app/page?x=1", back.header("location"));
        String session = back.cookie(SESSION_COOKIE);
        assertNotNull(session);
        Reply replay = send(gateway, "/app/page?x=1", "Cookie: " + SESSION_COOKIE + "=" + session);
        assertEquals(200, replay.status());
        assertTrue(replay.body().lines().anyMatch(line -> line.startsWith("x-amzn-oidc-identity: ")), replay.body());
        assertTrue(replay.body().contains("x-amzn-oidc-accesstoken: "), replay.body());
        String claims = new String(Base64.getUrlDecoder().decode(replay.body().lines()
                .filter(line -> line.startsWith("x-amzn-oidc-data: ")).findFirst().orElseThrow()
                .split(" ")[1].split("\\.")[1]), StandardCharsets.UTF_8);
        assertTrue(claims.contains("\"email\":\"" + EMAIL + "\""), claims);
    }

    @Test
    void aCodeCognitoDidNotIssueAtTheCallbackIsRefusedAndMakesNoSession() throws Exception {
        Gateway gateway = gateway("cognito-forged");
        Reply redirect = send(gateway, "/app");
        String state = query(redirect.header("location")).get("state");

        Reply back = send(gateway, "/oauth2/idpresponse?code=forged&state=" + encode(state),
                "Cookie: AWSALBAuthNonce=" + redirect.cookie("AWSALBAuthNonce"));

        assertEquals(401, back.status());
        assertNull(back.cookie(SESSION_COOKIE));
    }

    @Test
    void anActiveUsersSessionIsRenewedWithItsRefreshToken() throws Exception {
        Gateway gateway = newGateway("cognito-renew");
        Pool pool = pool(OWNER, "cognito-renew", gateway.dns());
        String session = signedIn(gateway, pool);
        String before = accessToken(send(gateway, "/app", "Cookie: " + SESSION_COOKIE + "=" + session));
        ElbV2AuthenticateTestSupport.endAccessToken(authentication, session);

        Reply renewed = send(gateway, "/app", "Cookie: " + SESSION_COOKIE + "=" + session);

        assertEquals(200, renewed.status());
        assertNotEquals(before, accessToken(renewed));
    }

    @Test
    void aClientWhoseFirstSecretWasDeletedStillSignsUsersInAndRenewsTheirSessions() throws Exception {
        Gateway gateway = newGateway("cognito-rotated");
        Pool pool = pool(OWNER, "cognito-rotated", gateway.dns());
        String client = "\"UserPoolId\":\"%s\",\"ClientId\":\"%s\"".formatted(pool.id(), pool.clientId());
        String first = cognito(OWNER, "ListUserPoolClientSecrets", "{" + client + "}")
                .path("ClientSecrets").path(0).path("ClientSecretId").asString();
        cognito(OWNER, "AddUserPoolClientSecret", "{" + client + "}");
        cognito(OWNER, "DeleteUserPoolClientSecret", "{" + client + ",\"ClientSecretId\":\"" + first + "\"}");

        String session = signedIn(gateway, pool);
        ElbV2AuthenticateTestSupport.endAccessToken(authentication, session);

        assertEquals(200, send(gateway, "/app", "Cookie: " + SESSION_COOKIE + "=" + session).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AdminDisableUser", "AdminUserGlobalSignOut", "AdminDeleteUser"})
    void aUserWhoMayNoLongerSignInIsSentToSignInOnceTheAccessTokenEnds(String action) throws Exception {
        Gateway gateway = newGateway("cognito-ended");
        Pool pool = pool(OWNER, "cognito-ended", gateway.dns());
        String session = signedIn(gateway, pool);
        cognito(OWNER, action, "{\"UserPoolId\":\"%s\",\"Username\":\"alice\"}".formatted(pool.id()));
        ElbV2AuthenticateTestSupport.endAccessToken(authentication, session);

        Reply ended = send(gateway, "/app", "Cookie: " + SESSION_COOKIE + "=" + session);

        assertEquals(302, ended.status());
        assertNull(authentication.sessions().findSession(session));
    }

    private String signedIn(Gateway gateway, Pool pool) throws Exception {
        ElbV2AuthenticateTestSupport.addRule(gateway, 10, "/app*", signInAt(pool.arn(), pool.clientId(), "authenticate"));
        Reply redirect = send(gateway, "/app");
        String session = send(gateway, signInAtTheHostedForm(redirect),
                "Cookie: AWSALBAuthNonce=" + redirect.cookie("AWSALBAuthNonce")).cookie(SESSION_COOKIE);
        assertNotNull(session);
        return session;
    }

    private static String accessToken(Reply reply) {
        return reply.body().lines().filter(line -> line.startsWith("x-amzn-oidc-accesstoken: "))
                .findFirst().orElseThrow();
    }

    @Test
    void aUserPoolOfAnotherAccountSignsNobodyInAndForwardsNothing() throws Exception {
        String otherAccount = TestAccounts.randomId();
        Gateway gateway = newGateway("cognito-foreign");
        Pool foreign = pool(otherAccount, "cognito-foreign", gateway.dns());
        String renamed = foreign.arn().replace(":" + otherAccount + ":", ":" + OWNER + ":");
        String client = foreign.clientId();
        ElbV2AuthenticateTestSupport.addRule(gateway, 10, "/app*", signInAt(foreign.arn(), client, "authenticate"));
        ElbV2AuthenticateTestSupport.addRule(gateway, 20, "/open*", signInAt(foreign.arn(), client, "allow"));
        ElbV2AuthenticateTestSupport.addRule(gateway, 30, "/renamed*", signInAt(renamed, client, "authenticate"));

        for (String path : List.of("/app", "/open", "/renamed")) {
            Reply reply = send(gateway, path);

            assertEquals(500, reply.status(), path);
            assertNull(reply.header("location"), path);
            assertNull(reply.cookie("AWSALBAuthNonce"), path);
        }
    }

    @Test
    void anArnThatIsNotTheUserPoolsOwnSignsNobodyIn() throws Exception {
        Gateway gateway = newGateway("cognito-arn");
        Pool pool = pool(OWNER, "cognito-arn", gateway.dns());
        List<String> others = List.of(pool.arn().replaceFirst("^arn:aws:", "arn:aws-cn:"),
                pool.arn().replaceFirst(":cognito-idp:[^:]+:", ":cognito-idp:eu-west-3:"));
        for (int i = 0; i < others.size(); i++) {
            ElbV2AuthenticateTestSupport.addRule(gateway, 10 + i, "/" + i,
                    signInAt(others.get(i), pool.clientId(), "authenticate"));

            Reply reply = send(gateway, "/" + i);

            assertEquals(500, reply.status(), others.get(i));
            assertNull(reply.header("location"), others.get(i));
            assertNull(reply.cookie("AWSALBAuthNonce"), others.get(i));
        }
    }

    /** The browser's part: follow the redirect to the hosted form, post the credentials, return the callback. */
    private static String signInAtTheHostedForm(Reply redirect) {
        String location = redirect.header("location");
        Response authorize = given().redirects().follow(false).queryParams(query(location))
                .when().get(URI.create(location).getPath());
        authorize.then().statusCode(302);
        String loginLocation = authorize.getHeader("Location");
        Response page = given().redirects().follow(false).queryParams(query(loginLocation))
                .when().get(URI.create(loginLocation).getPath());
        page.then().statusCode(200);
        String html = page.asString();
        Matcher action = FORM_ACTION.matcher(html);
        assertTrue(action.find(), html);
        Map<String, String> fields = new LinkedHashMap<>();
        Matcher hidden = HIDDEN_FIELD.matcher(html);
        while (hidden.find()) {
            fields.put(hidden.group(1), hidden.group(2).replace("&amp;", "&").replace("&quot;", "\""));
        }
        Response submitted = given().redirects().follow(false).cookie("XSRF-TOKEN", page.getCookie("XSRF-TOKEN"))
                .formParams(fields).formParam("username", "alice").formParam("password", PASSWORD)
                .when().post(action.group(1).replace("&amp;", "&"));
        submitted.then().statusCode(302);
        URI callback = URI.create(submitted.getHeader("Location"));
        return callback.getRawPath() + "?" + callback.getRawQuery();
    }

    private Gateway gateway(String name) throws Exception {
        Gateway gateway = newGateway(name);
        Pool pool = pool(OWNER, name, gateway.dns());
        ElbV2AuthenticateTestSupport.addRule(gateway, 10, "/app*", signInAt(pool.arn(), pool.clientId(), "authenticate"));
        return gateway;
    }

    private Gateway newGateway(String name) {
        Gateway gateway = ElbV2AuthenticateTestSupport.gateway(name, acmService, port, target.getAddress().getPort());
        CREATED.add(gateway);
        return gateway;
    }

    private record Pool(String id, String arn, String clientId) {}

    /** A user pool of {@code account} with the user alice and a client for the load balancer at {@code dns}. */
    private static Pool pool(String account, String name, String dns) {
        JsonNode pool = cognito(account, "CreateUserPool", "{\"PoolName\":\"alb-" + name + "\"}").path("UserPool");
        String poolId = pool.path("Id").asString();
        String clientId = cognito(account, "CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"alb","GenerateSecret":true,"AllowedOAuthFlows":["code"],
                 "AllowedOAuthFlowsUserPoolClient":true,"AllowedOAuthScopes":["openid","email"],
                 "CallbackURLs":["https://%s/oauth2/idpresponse"],"SupportedIdentityProviders":["COGNITO"]}
                """.formatted(poolId, dns)).path("UserPoolClient").path("ClientId").asString();
        cognito(account, "AdminCreateUser", """
                {"UserPoolId":"%s","Username":"alice","UserAttributes":[{"Name":"email","Value":"%s"}]}
                """.formatted(poolId, EMAIL));
        cognito(account, "AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"alice","Password":"%s","Permanent":true}
                """.formatted(poolId, PASSWORD));
        return new Pool(poolId, pool.path("Arn").asString(), clientId);
    }

    private static JsonNode cognito(String account, String action, String body) {
        String answer = given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                        + "/20261224/us-east-1/cognito-idp/aws4_request")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action)
                .contentType("application/x-amz-json-1.1").body(body)
                .when().post("/").then().statusCode(200).extract().asString();
        return JSON.readTree(answer.isEmpty() ? "{}" : answer);
    }

    private static Action signInAt(String poolArn, String clientId, String onUnauthenticated) {
        return Action.builder().type(ActionTypeEnum.AUTHENTICATE_COGNITO)
                .authenticateCognitoConfig(AuthenticateCognitoActionConfig.builder()
                        .userPoolArn(poolArn).userPoolClientId(clientId)
                        .userPoolDomain("alb-domain").scope("openid email")
                        .onUnauthenticatedRequest(onUnauthenticated).build()).build();
    }

    private Reply send(Gateway gateway, String path, String... headers) throws Exception {
        return ElbV2AuthenticateTestSupport.send(port, gateway.dns(), path, headers);
    }
}
