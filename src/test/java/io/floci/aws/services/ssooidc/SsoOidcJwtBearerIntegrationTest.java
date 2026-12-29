package io.floci.aws.services.ssooidc;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.testing.LocalOidcIssuer;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code CreateTokenWithIAM}'s JWT Bearer grant takes only an assertion its trusted token issuer signed, verified with
 * the keys the issuer publishes, and carrying the claims the IAM Identity Center User Guide requires.
 */
@QuarkusTest
class SsoOidcJwtBearerIntegrationTest {

    private static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    private static final String AUDIENCE = "floci-app";
    private static final String NOT_AUTHORIZED = "assertion issuer, audience or signature is not authorized";
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/sso-oauth/aws4_request";

    @Inject
    SsoAdminService ssoAdminService;

    @Inject
    IdentityStoreService identityStore;

    @Inject
    ObjectMapper mapper;

    private LocalOidcIssuer issuer;
    private String trustedIssuerArn;
    private String applicationArn;
    private String subject;
    private String userId;

    @BeforeEach
    void trustTheIssuer() throws Exception {
        issuer = LocalOidcIssuer.start();
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        trustedIssuerArn = trustedIssuer(ssoAdminService.getInstanceArn(), "000000000000", "issuer-" + suffix);

        ObjectNode application = mapper.createObjectNode();
        application.put("InstanceArn", ssoAdminService.getInstanceArn());
        application.put("ApplicationProviderArn", "arn:aws:sso::aws:applicationProvider/custom");
        application.put("Name", "JWT Bearer " + suffix);
        applicationArn = ssoAdminService.createApplication(application, "000000000000", "us-east-1").applicationArn();

        ObjectNode authentication = mapper.createObjectNode();
        authentication.put("ApplicationArn", applicationArn);
        authentication.put("AuthenticationMethodType", "IAM");
        ObjectNode policy = authentication.putObject("AuthenticationMethod").putObject("Iam").putObject("ActorPolicy");
        policy.put("Version", "2012-10-17");
        policy.putArray("Statement").addObject().put("Effect", "Allow").put("Principal", "*")
                .put("Action", "sso-oauth:CreateTokenWithIAM").put("Resource", "*");
        ssoAdminService.putApplicationAuthenticationMethod(authentication);

        grantTo(trustedIssuerArn);

        subject = "jane-" + suffix;
        userId = identityStore.createUser(inStore().put("UserName", subject)).userId();
        ssoAdminService.createApplicationAssignment(assignment(userId, "USER"));
    }

    private String trustedIssuer(String instanceArn, String account, String name) {
        ObjectNode trusted = mapper.createObjectNode();
        trusted.put("InstanceArn", instanceArn);
        trusted.put("Name", name);
        trusted.put("TrustedTokenIssuerType", "OIDC_JWT");
        trusted.putObject("TrustedTokenIssuerConfiguration").putObject("OidcJwtConfiguration")
                .put("IssuerUrl", issuer.url())
                .put("ClaimAttributePath", "sub")
                .put("IdentityStoreAttributePath", "userName")
                .put("JwksRetrievalOption", "OPEN_ID_DISCOVERY");
        return ssoAdminService.createTrustedTokenIssuer(trusted, account).trustedTokenIssuerArn();
    }

    private void grantTo(String issuerArn) {
        ObjectNode grant = mapper.createObjectNode();
        grant.put("ApplicationArn", applicationArn);
        grant.put("GrantType", GRANT_TYPE);
        ObjectNode authorized = grant.putObject("Grant").putObject("JwtBearer").putArray("AuthorizedTokenIssuers")
                .addObject();
        authorized.put("TrustedTokenIssuerArn", issuerArn);
        authorized.putArray("AuthorizedAudiences").add(AUDIENCE);
        ssoAdminService.putApplicationGrant(grant);
    }

    @AfterEach
    void removeTheIssuer() {
        issuer.close();
        if (applicationArn != null) {
            ssoAdminService.deleteApplication(applicationArn);
        }
        if (trustedIssuerArn != null) {
            ssoAdminService.deleteTrustedTokenIssuer(
                    mapper.createObjectNode().put("TrustedTokenIssuerArn", trustedIssuerArn));
        }
        if (userId != null && identityStore.findUser(ssoAdminService.getIdentityStoreId(), userId).isPresent()) {
            identityStore.deleteUser(inStore().put("UserId", userId));
        }
    }

    @Test
    void anAssertionTheTrustedIssuerSignedIsExchangedForATokenOfItsUser() throws Exception {
        String idToken = exchange(issuer.sign(claims().toString())).statusCode(200)
                .body("accessToken", matchesPattern("[0-9a-f]{64}"))
                .body("awsAdditionalDetails.identityContext", not(blankOrNullString()))
                .extract().path("idToken");

        assertEquals(userId, mapper.readTree(Base64Url.decode(idToken.split("\\.")[1])).path("sub").stringValue());
    }

    /** AWS answers an assertion whose mapped claim is no user's with {@code InvalidGrantException}. */
    @Test
    void anAssertionOfNoUserOfTheIdentityStoreIsRefused() throws Exception {
        refused(exchange(issuer.sign(claims().put("sub", "someone-else").toString())), "Resource not found");

        identityStore.deleteUser(inStore().put("UserId", userId));
        refused(exchange(issuer.sign(claims().toString())), "Resource not found");
    }

    /** The claim "prevents tokens that have the same JTI from being reused for token exchanges", the guide says. */
    @Test
    void anAssertionWithAJtiIsExchangedOnce() throws Exception {
        String once = issuer.sign(claims().put("jti", "first").toString());
        exchange(once).statusCode(200);

        refused(exchange(once), "assertion has already been exchanged");
        refused(exchange(issuer.sign(claims().put("jti", "first").put("exp", Instant.now().getEpochSecond() + 900)
                .toString())), "assertion has already been exchanged");
        exchange(issuer.sign(claims().put("jti", "second").toString())).statusCode(200);
    }

    @Test
    void aDisabledApplicationGivesNoTokenAndNoCode() throws Exception {
        String callback = "http://127.0.0.1:8400/callback";
        ObjectNode code = mapper.createObjectNode().put("ApplicationArn", applicationArn)
                .put("GrantType", "authorization_code");
        code.putObject("Grant").putObject("AuthorizationCode").putArray("RedirectUris").add(callback);
        ssoAdminService.putApplicationGrant(code);

        status("DISABLED");
        disabled(exchange(issuer.sign(claims().toString())));
        disabled(authorize(callback));

        status("ENABLED");
        exchange(issuer.sign(claims().toString())).statusCode(200);
        authorize(callback).statusCode(303);
    }

    private void status(String status) {
        ssoAdminService.updateApplication(mapper.createObjectNode().put("ApplicationArn", applicationArn)
                .put("Status", status));
    }

    private ValidatableResponse authorize(String callback) {
        return given().redirects().follow(false).queryParam("response_type", "code")
                .queryParam("client_id", applicationArn).queryParam("redirect_uri", callback)
                .queryParam("code_challenge", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
                .queryParam("code_challenge_method", "S256").when().get("/authorize").then();
    }

    private static void disabled(ValidatableResponse response) {
        response.statusCode(400).header("x-amzn-ErrorType", "UnauthorizedClientException")
                .body("error", equalTo("unauthorized_client"))
                .body("error_description", equalTo("The application is disabled"));
    }

    /** "After you enable account access, the application can programmatically call Identity portal API operations". */
    @Test
    void anApplicationsTokenOpensThePortalOnceItsApplicationHasTheScope() throws Exception {
        accounts(token(assertion())).statusCode(401).body("__type", containsString("UnauthorizedException"));

        ssoAdminService.putApplicationAccessScope(mapper.createObjectNode().put("ApplicationArn", applicationArn)
                .put("Scope", "sso:account:access"));
        accounts(token(assertion())).statusCode(200);
        accounts(exchange(issuer.sign(claims().toString()))).statusCode(401);
    }

    private ObjectNode assertion() throws Exception {
        return mapper.createObjectNode().put("clientId", applicationArn).put("grantType", GRANT_TYPE)
                .put("assertion", issuer.sign(claims().toString()));
    }

    private static ValidatableResponse accounts(ValidatableResponse token) {
        String accessToken = token.statusCode(200).extract().path("accessToken");
        return given().header("x-amz-sso_bearer_token", accessToken).when().get("/assignment/accounts").then();
    }

    @Test
    void anIssuerOfAnotherInstanceIsNotTrusted() throws Exception {
        String account = TestAccounts.randomId();
        String instance = ssoAdminService.createInstance(mapper.createObjectNode(), account, "us-east-1").instanceArn();
        try {
            grantTo(trustedIssuer(instance, account, "issuer-of-another-instance"));

            refused(exchange(issuer.sign(claims().toString())), NOT_AUTHORIZED);
        } finally {
            ssoAdminService.deleteInstance(mapper.createObjectNode().put("InstanceArn", instance), account);
        }
    }

    @Test
    void anApplicationThatRequiresAssignmentsGivesTokensToAssignedUsersAlone() throws Exception {
        ssoAdminService.deleteApplicationAssignment(assignment(userId, "USER"));
        notAssigned(exchange(issuer.sign(claims().toString())));

        String groupId = identityStore.createGroup(inStore().put("DisplayName", subject)).groupId();
        ObjectNode membership = inStore().put("GroupId", groupId);
        membership.putObject("MemberId").put("UserId", userId);
        identityStore.createMembership(membership);
        ssoAdminService.createApplicationAssignment(assignment(groupId, "GROUP"));
        String refreshToken = exchange(issuer.sign(claims().toString())).statusCode(200).extract().path("refreshToken");

        identityStore.deleteGroup(inStore().put("GroupId", groupId));
        notAssigned(exchange(issuer.sign(claims().toString())));
        refreshGrant();
        notAssigned(token(mapper.createObjectNode().put("clientId", applicationArn).put("grantType", "refresh_token")
                .put("refreshToken", refreshToken)));

        ssoAdminService.putApplicationAssignmentConfiguration(mapper.createObjectNode()
                .put("ApplicationArn", applicationArn).put("AssignmentRequired", false));
        exchange(issuer.sign(claims().toString())).statusCode(200);
    }

    private void refreshGrant() {
        ObjectNode grant = mapper.createObjectNode().put("ApplicationArn", applicationArn)
                .put("GrantType", "refresh_token");
        grant.putObject("Grant").putObject("RefreshToken");
        ssoAdminService.putApplicationGrant(grant);
    }

    private static void notAssigned(ValidatableResponse response) {
        response.statusCode(400).header("x-amzn-ErrorType", "AccessDeniedException")
                .body("error", equalTo("access_denied"))
                .body("error_description", equalTo("The user is not assigned to the application"));
    }

    private ObjectNode assignment(String principalId, String principalType) {
        return mapper.createObjectNode().put("ApplicationArn", applicationArn).put("PrincipalId", principalId)
                .put("PrincipalType", principalType);
    }

    private ObjectNode inStore() {
        return mapper.createObjectNode().put("IdentityStoreId", ssoAdminService.getIdentityStoreId());
    }

    /**
     * The trusted token issuer requirements name no {@code kid}, and OpenID Connect Core 1.0 asks for one only where
     * the issuer publishes several keys, so an assertion naming none is verified with the one key the issuer publishes.
     * The named assertion first refreshes any key set cached for an earlier issuer on the same port.
     */
    @Test
    void anAssertionNamingNoKeyIsVerifiedWithTheOneKeyTheIssuerPublishes() throws Exception {
        exchange(issuer.sign(claims().toString())).statusCode(200);

        exchange(issuer.signNamingNoKey(claims().toString())).statusCode(200)
                .body("accessToken", matchesPattern("[0-9a-f]{64}"));
    }

    @Test
    void anAssertionWhoseClaimsWereChangedAfterSigningIsRefused() throws Exception {
        String[] signed = issuer.sign(claims().toString()).split("\\.");
        String forged = Base64Url.encode(claims().put("sub", "someone-else").toString());

        refused(exchange(signed[0] + "." + forged + "." + signed[2]), NOT_AUTHORIZED);
    }

    @Test
    void anUnsignedAssertionIsRefused() {
        String unsigned = Base64Url.encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "."
                + Base64Url.encode(claims().toString()) + ".";

        refused(exchange(unsigned), NOT_AUTHORIZED);
    }

    @Test
    void anAssertionAnotherKeySignedIsRefusedWhicheverKeyItNames() throws Exception {
        for (String kid : new String[] {issuer.keyId(), "a-key-the-issuer-does-not-publish", null}) {
            refused(exchange(LocalOidcIssuer.sign(claims().toString(), kid, LocalOidcIssuer.rsaKeys().getPrivate())),
                    NOT_AUTHORIZED);
        }
    }

    @Test
    void anAssertionIsRefusedWhenTheIssuersKeysCannotBeRead() throws Exception {
        String assertion = issuer.sign(claims().toString());
        issuer.close();

        refused(exchange(assertion), NOT_AUTHORIZED);
    }

    @Test
    void anAssertionForAnotherAudienceOrIssuerIsRefusedWithoutReadingTheIssuersKeys() throws Exception {
        refused(exchange(issuer.sign(claims().put("aud", "another-app").toString())), NOT_AUTHORIZED);
        refused(exchange(issuer.sign(claims().put("iss", issuer.url() + "/other").toString())), NOT_AUTHORIZED);

        assertEquals(0, issuer.requests());
    }

    @ParameterizedTest
    @ValueSource(strings = {"iss", "sub", "aud", "exp"})
    void anAssertionWithoutAClaimTheGuideRequiresIsRefused(String claim) throws Exception {
        ObjectNode claims = claims();
        claims.remove(claim);

        refused(exchange(issuer.sign(claims.toString())), "assertion must contain " + claim);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "\"claims\""})
    void anAssertionWhosePayloadIsNoObjectIsRefused(String payload) throws Exception {
        refused(exchange(issuer.sign(payload)), "assertion must contain exp");
    }

    @Test
    void anAssertionOutsideItsValidityIsRefused() throws Exception {
        long now = Instant.now().getEpochSecond();

        exchange(issuer.sign(claims().put("exp", now - 60).toString())).statusCode(400)
                .header("x-amzn-ErrorType", "ExpiredTokenException").body("error", equalTo("expired_token"));
        refused(exchange(issuer.sign(claims().put("nbf", now + 600).toString())), "assertion is not valid yet");
    }

    private ObjectNode claims() {
        return mapper.createObjectNode().put("iss", issuer.url()).put("sub", subject).put("aud", AUDIENCE)
                .put("exp", Instant.now().getEpochSecond() + 600);
    }

    private ValidatableResponse exchange(String assertion) {
        ObjectNode request = mapper.createObjectNode().put("clientId", applicationArn).put("grantType", GRANT_TYPE)
                .put("assertion", assertion);
        request.putArray("scope").add("openid");
        return token(request);
    }

    private static ValidatableResponse token(ObjectNode request) {
        return given().contentType("application/json").header("Authorization", AUTH_HEADER).body(request.toString())
                .when().post("/token?aws_iam=t").then();
    }

    private static void refused(ValidatableResponse response, String description) {
        response.statusCode(400).header("x-amzn-ErrorType", "InvalidGrantException")
                .body("error", equalTo("invalid_grant")).body("error_description", equalTo(description));
    }
}
