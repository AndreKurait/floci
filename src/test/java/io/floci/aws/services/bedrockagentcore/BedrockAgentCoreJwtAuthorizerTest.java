package io.floci.aws.services.bedrockagentcore;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.bedrockagentcore.BedrockAgentCoreJwtAuthorizer.InboundAuthorizer;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.function.Supplier;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The developer guide: "If more than one is used, the authorizer will verify them all." */
@ResourceLock(ParallelLocks.PORTS)
class BedrockAgentCoreJwtAuthorizerTest {

    private static final long NOW = 1_800_000_000L;
    private static final String DISCOVERY = "https://idp.example/tenant/.well-known/openid-configuration";
    private static final String ISSUER = "https://issuer.example/tenant";
    private static final String CLAIMS = "\"iss\":\"" + ISSUER + "\",\"exp\":" + (NOW + 60)
            + ",\"client_id\":\"client\",\"aud\":[\"other\",\"agents\"],\"scope\":\"read invoke\","
            + "\"department\":\"engineering\",\"groups\":[\"dev\",\"ops\"]";
    private static final String EVERY_CHECK = """
            {"discoveryUrl": "%s", "allowedClients": ["first", "client"], "allowedAudience": ["agents"],
             "allowedScopes": ["invoke"], "customClaims": [
              {"inboundTokenClaimName": "department", "inboundTokenClaimValueType": "STRING",
               "authorizingClaimMatchValue": {"claimMatchOperator": "EQUALS",
                 "claimMatchValue": {"matchValueString": "engineering"}}},
              {"inboundTokenClaimName": "groups", "inboundTokenClaimValueType": "STRING_ARRAY",
               "authorizingClaimMatchValue": {"claimMatchOperator": "CONTAINS",
                 "claimMatchValue": {"matchValueString": "ops"}}},
              {"inboundTokenClaimName": "groups", "inboundTokenClaimValueType": "STRING_ARRAY",
               "authorizingClaimMatchValue": {"claimMatchOperator": "CONTAINS_ANY",
                 "claimMatchValue": {"matchValueStringList": ["admin", "dev"]}}}]}""".formatted(DISCOVERY);

    private static final Supplier<Optional<JsonNode>> NONE = Optional::empty;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final JwtSignatureVerifier signatures = inlineMock(JwtSignatureVerifier.class);
    private final CognitoService userPools = inlineMock(CognitoService.class);
    private BedrockAgentCoreJwtAuthorizer authorizer;

    @BeforeEach
    void setUp() throws Exception {
        when(signatures.verifyByDiscoveryUrl(anyString(), eq(DISCOVERY))).thenReturn(Optional.of(ISSUER));
        when(userPools.getIssuer(anyString())).thenAnswer(call -> "http://localhost:4566/" + call.getArgument(0));
        when(userPools.inAccountOf(anyString(), any(), any()))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
        authorizer = authorizer(true);
    }

    private BedrockAgentCoreJwtAuthorizer authorizer(boolean enforcementEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(enforcementEnabled);
        return new BedrockAgentCoreJwtAuthorizer(mapper, signatures, userPools,
                Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC), config);
    }

    @Test
    void aTokenThatPassesEveryCheckIsAdmitted() {
        assertDoesNotThrow(() -> invoke(EVERY_CHECK, CLAIMS));
        assertDoesNotThrow(() -> invoke("{\"discoveryUrl\": \"" + DISCOVERY + "\"}",
                "\"iss\":\"" + ISSUER + "\",\"exp\":" + (NOW + 1)));
        assertDoesNotThrow(() -> invoke(EVERY_CHECK, CLAIMS.replace("\"exp\":1800000060", "\"exp\":1800000000.5")));
        assertDoesNotThrow(() -> invoke(EVERY_CHECK,
                CLAIMS.replace("\"exp\":1800000060", "\"exp\":99999999999999999999")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"iss\":\"https://issuer.example/tenant\"|\"iss\":\"https://other.example\"",
            "\"iss\":\"https://issuer.example/tenant\",|",
            "\"exp\":1800000060|\"nbf\":1800000001,\"exp\":1800000060",
            "\"exp\":1800000060,|",
            "\"exp\":1800000060|\"exp\":\"1800000060\"",
            "\"exp\":1800000060|\"nbf\":99999999999999999999,\"exp\":1800000060",
            "\"exp\":1800000060|\"nbf\":1800000000.5,\"exp\":1800000060",
            "\"client_id\":\"client\"|\"client_id\":\"another\"",
            "\"client_id\":\"client\",|",
            "\"agents\"|\"websites\"",
            "read invoke|read",
            "engineering|sales",
            "\"dev\",|",
            ",\"ops\"|",
    })
    void aTokenThatFailsOneCheckIsRefused(String change) {
        String[] fromTo = change.split("\\|", -1);

        assertNotValid(() -> invoke(EVERY_CHECK, CLAIMS.replace(fromTo[0], fromTo[1])));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1800000000", "1799999999.5", "-99999999999999999999"})
    void anExpiredTokenIsRefusedAsExpired(String expiry) {
        assertRefused("UnrecognizedClientException", 401, "Token has expired",
                () -> invoke(EVERY_CHECK, CLAIMS.replace("1800000060", expiry)));
    }

    @Test
    void aTokenWhoseSignatureIsNotVerifiedIsRefused() throws Exception {
        when(signatures.verifyByDiscoveryUrl(anyString(), eq(DISCOVERY)))
                .thenThrow(new JwtSignatureVerifier.JwtVerificationException("Token signature is invalid"));

        assertNotValid(() -> invoke(EVERY_CHECK, CLAIMS));
        assertNotValid(() -> invoke(EVERY_CHECK, CLAIMS.replace("1800000060", "1800000000")));
        assertNotValid(() -> authorizer.requireAdmitted(mapper.readTree(EVERY_CHECK), "Bearer opaque"));
        assertNotValid(() -> authorizer.requireAdmitted(mapper.readTree(EVERY_CHECK), "Bearer a.!.c"));
    }

    /** An authorizer is stored as it was given, a list as a text or an empty one too, and what is set restricts. */
    @ParameterizedTest
    @ValueSource(strings = {
            "\"allowedClients\": \"another\"", "\"allowedClients\": []", "\"allowedClients\": 1",
            "\"allowedAudience\": \"another\"", "\"allowedAudience\": []",
            "\"allowedScopes\": \"another\"", "\"allowedScopes\": []",
            "\"customClaims\": \"department\"", "\"customClaims\": []", "\"customClaims\": {\"a\": 1}",
            "\"allowedWorkloadConfiguration\": \"gateway\"",
            "\"allowedWorkloadConfiguration\": {\"workloadIdentities\": [\"gateway\"]}",
    })
    void aCheckThatIsSetInAnyFormRefusesATokenItDoesNotName(String check) {
        assertNotValid(() -> invoke("{\"discoveryUrl\": \"" + DISCOVERY + "\", " + check + "}", CLAIMS));
    }

    @Test
    void aCheckThatIsNullIsNotSet() {
        assertDoesNotThrow(() -> invoke("{\"discoveryUrl\": \"" + DISCOVERY + "\", \"allowedClients\": null, "
                + "\"allowedAudience\": null, \"allowedScopes\": null, \"customClaims\": null, "
                + "\"allowedWorkloadConfiguration\": null}", CLAIMS));
    }

    /** The authorizer is the one the request was left to, and one that was left to none is not run unchecked. */
    @Test
    void aBearerRequestIsCheckedByTheAuthorizerItWasLeftToWithEnforcementOn() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Authorization")).thenReturn("Bearer " + token(CLAIMS));
        when(request.getProperty(BedrockAgentCoreJwtAuthorizer.AUTHORIZER_PROPERTY)).thenReturn(
                new InboundAuthorizer("arn", "pinned", mapper.readTree(EVERY_CHECK)));

        assertDoesNotThrow(() -> authorizer.requireAdmitted(request, "arn", "pinned", NONE));
        assertNotValid(() -> authorizer.requireAdmitted(request, "arn", null, NONE));
        assertNotValid(() -> authorizer.requireAdmitted(request, "arn", "other", NONE));
        assertNotValid(() -> authorizer.requireAdmitted(request, "another", "pinned", NONE));
        when(request.getProperty(BedrockAgentCoreJwtAuthorizer.AUTHORIZER_PROPERTY)).thenReturn(null);
        assertNotValid(() -> authorizer.requireAdmitted(request, "arn", "pinned", NONE));
        assertDoesNotThrow(() -> authorizer(false).requireAdmitted(request, "arn", "pinned", NONE));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "AWS4-HMAC-SHA256 Credential=AKID/20270115/us-east-1/bedrock-agentcore/aws4_request")
    void aRequestWithoutABearerTokenIsRefusedByATargetThatTakesThemWithEnforcementOn(String authorization) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Authorization")).thenReturn(authorization);
        Supplier<Optional<JsonNode>> served = () -> Optional.of(mapper.readTree(EVERY_CHECK));

        assertRefused("AccessDeniedException", 403, "Authorization method mismatch",
                () -> authorizer.requireAdmitted(request, "arn", null, served));
        assertDoesNotThrow(() -> authorizer.requireAdmitted(request, "arn", null, NONE));
        assertDoesNotThrow(() -> authorizer(false).requireAdmitted(request, "arn", null, served));
    }

    /** The guide's discovery URL of a user pool is Amazon Cognito's; Floci's pools serve theirs at Floci's address. */
    @ParameterizedTest
    @ValueSource(strings = {"https://cognito-idp.us-east-1.amazonaws.com/", "http://localhost:4566/"})
    void aFlociUserPoolsTokenIsVerifiedWithThePoolsOwnKey(String host) throws Exception {
        String pool = "us-east-1_example";
        String configured = "{\"discoveryUrl\": \"" + host + pool + "/.well-known/openid-configuration\"}";
        String claims = "\"iss\":\"http://localhost:4566/" + pool + "\",\"exp\":" + (NOW + 60);
        when(userPools.verifiedIssuingPoolId(anyString())).thenReturn(Optional.of(pool), Optional.empty(),
                Optional.of("us-east-1_another"));

        assertDoesNotThrow(() -> invoke(configured, claims));
        assertNotValid(() -> invoke(configured, claims));
        assertNotValid(() -> invoke(configured, claims));
        verify(signatures, never()).verifyByDiscoveryUrl(anyString(), anyString());
    }

    private void invoke(String configured, String claims) {
        authorizer.requireAdmitted(mapper.readTree(configured), "Bearer " + token(claims));
    }

    private static String token(String claims) {
        return base64("{\"alg\":\"RS256\"}") + "." + base64("{" + claims + "}") + "." + base64("signature");
    }

    private static void assertNotValid(Executable call) {
        assertRefused("UnrecognizedClientException", 401, "Invalid inbound token", call);
    }

    private static String base64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
