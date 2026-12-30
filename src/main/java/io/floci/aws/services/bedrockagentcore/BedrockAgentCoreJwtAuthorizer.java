package io.floci.aws.services.bedrockagentcore;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.auth.BearerTokens;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.cognito.CognitoService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the bearer token of an AgentCore invocation against the {@code customJWTAuthorizer} of the runtime or harness
 * it names. The developer guide's inbound JWT authorizer "will use the configured discovery URL to fetch the public
 * keys and authorization server endpoint to perform the JWT validation", the token's {@code iss} has to be the issuer
 * the discovery document names, and of the allowed audiences, clients and scopes and the required custom claims, "If
 * more than one is used, the authorizer will verify them all".
 *
 * <p>A user pool of this Floci is verified with its own key, whether the discovery URL is the one Floci serves or the
 * {@code cognito-idp.<region>.amazonaws.com} one the guide shows. Any other issuer's documents are fetched under the
 * policy of the other JWT consumers ({@link JwtSignatureVerifier}). What cannot be verified is refused.
 *
 * <p>The refusals are those of "Debugging JWT auth failures" in AWS's agent toolkit, see
 * <a href="https://github.com/aws/agent-toolkit-for-aws/blob/4115119642690da3677f9da8daa1dd0d12dc1eec/plugins/aws-agents/skills/agents-harden/SKILL.md">
 * agents-harden</a>: 401 for a token the validator rejects, 403 for a signed request to a target that takes tokens.
 *
 * <p>As the signature of a SigV4 request, a token is checked with IAM enforcement on.
 */
@ApplicationScoped
public class BedrockAgentCoreJwtAuthorizer {

    /** The {@link InboundAuthorizer} that {@link BedrockAgentCoreInboundAuthFilter} left a bearer request to. */
    static final String AUTHORIZER_PROPERTY = "floci.bedrock-agentcore.jwt-authorizer";

    /** A {@code customJWTAuthorizer} and the target it was read for. */
    record InboundAuthorizer(String arn, String qualifier, JsonNode configuration) {

        private boolean isFor(String invokedArn, String invokedQualifier) {
            return Objects.equals(arn, invokedArn) && Objects.equals(qualifier, invokedQualifier);
        }
    }

    private static final Logger LOG = Logger.getLogger(BedrockAgentCoreJwtAuthorizer.class);
    private static final String INVALID = "Invalid inbound token";
    private static final String EXPIRED = "Token has expired";
    private static final String OPENID_CONFIGURATION = "/.well-known/openid-configuration";
    private static final Pattern USER_POOL_ISSUER =
            Pattern.compile("https://cognito-idp\\.[a-z0-9-]+\\.[a-z0-9.-]+/([^/]+)");

    private final ObjectMapper objectMapper;
    private final JwtSignatureVerifier signatureVerifier;
    private final CognitoService userPools;
    private final Clock clock;
    private final boolean enforcementEnabled;

    @Inject
    public BedrockAgentCoreJwtAuthorizer(ObjectMapper objectMapper, JwtSignatureVerifier signatureVerifier,
                                         CognitoService userPools, Clock clock, EmulatorConfig config) {
        this.objectMapper = objectMapper;
        this.signatureVerifier = signatureVerifier;
        this.userPools = userPools;
        this.clock = clock;
        this.enforcementEnabled = config.services().iam().enforcementEnabled();
    }

    /**
     * Refuses a bearer request whose token the authorizer it was left to does not take. The authorizer is the one the
     * filter found, not one read again: a target that changed in between would run what neither IAM nor an authorizer
     * decided. A bearer request that was left to none, or to that of another target than {@code arn} and
     * {@code qualifier}, is refused: the filter reads the query before the names of the operation are known.
     *
     * <p>A signed request, which IAM has allowed by now, is refused by a target that takes bearer tokens, whose
     * authorizer {@code served} reads. The answer is the one AWS's agent toolkit gives for a runtime "configured for
     * {@code CUSTOM_JWT} but the caller's request is being SigV4-signed".
     */
    void requireAdmitted(ContainerRequestContext request, String arn, String qualifier,
                         Supplier<Optional<JsonNode>> served) {
        if (!enforcementEnabled) {
            return;
        }
        String authorization = request.getHeaderString(HttpHeaders.AUTHORIZATION);
        if (BearerTokens.isBearerToken(authorization)) {
            requireAdmitted(request.getProperty(AUTHORIZER_PROPERTY) instanceof InboundAuthorizer read
                    && read.isFor(arn, qualifier) ? read.configuration() : MissingNode.getInstance(), authorization);
        } else if (served.get().isPresent()) {
            throw new AwsException("AccessDeniedException", "Authorization method mismatch", 403);
        }
    }

    /** Refuses the invocation whose {@code Authorization} header carries a token {@code authorizer} does not take. */
    void requireAdmitted(JsonNode authorizer, String authorization) {
        String refusal = refusal(authorizer, BearerTokens.token(authorization));
        if (refusal != null) {
            LOG.debugv("AgentCore bearer token refused: {0}", refusal);
            throw new AwsException("UnrecognizedClientException", EXPIRED.equals(refusal) ? EXPIRED : INVALID, 401);
        }
    }

    /** Why {@code authorizer} does not take {@code token}, {@link #EXPIRED} where that is why; null when it does. */
    private String refusal(JsonNode authorizer, String token) {
        JsonNode claims = claims(token);
        if (claims == null) {
            return "it is no JWT";
        }
        if (!issued(authorizer, token, JsonNodes.asText(claims.path("iss"), ""))) {
            return "its signature or issuer is not verified";
        }
        long now = clock.instant().getEpochSecond();
        double expiry = seconds(claims.path("exp"));
        if (expiry <= now) {
            return EXPIRED;
        }
        if (Double.isNaN(expiry)) {
            return "it has no exp";
        }
        if (claims.hasNonNull("nbf") && !(seconds(claims.path("nbf")) <= now)) {
            return "it is not valid yet";
        }
        if (!allows(authorizer.path("allowedAudience"), texts(claims.path("aud")))) {
            return "its aud is not allowed";
        }
        if (!allows(authorizer.path("allowedClients"), texts(claims.path("client_id")))) {
            return "its client_id is not allowed";
        }
        if (!allows(authorizer.path("allowedScopes"), scopes(claims.path("scope")))) {
            return "its scope is not allowed";
        }
        JsonNode customClaims = authorizer.path("customClaims");
        if (isSet(customClaims) && (!customClaims.isArray() || customClaims.isEmpty())) {
            return "its authorizer's customClaims name no claim";
        }
        for (JsonNode rule : customClaims) {
            if (!matches(rule, claims)) {
                return "its claim " + JsonNodes.asText(rule.path("inboundTokenClaimName"), "") + " does not match";
            }
        }
        // The guide's runtime "accepts a request only when its identity chain includes that gateway", and a request
        // sent to the runtime itself has no gateway in it.
        return isSet(authorizer.path("allowedWorkloadConfiguration")) ? "it comes through no gateway" : null;
    }

    /** A NumericDate, which may have a fraction or be beyond a long; NaN, which no comparison passes, for no number. */
    private static double seconds(JsonNode claim) {
        return claim.isNumber() ? claim.numberValue().doubleValue() : Double.NaN;
    }

    private boolean issued(JsonNode authorizer, String token, String issuer) {
        if (issuer.isBlank()) {
            return false;
        }
        String discoveryUrl = JsonNodes.asText(authorizer.path("discoveryUrl"), "");
        Optional<String> userPoolId = userPoolId(discoveryUrl);
        if (userPoolId.isPresent() && issuer.equals(userPools.getIssuer(userPoolId.get()))) {
            return userPools.inAccountOf(userPoolId.get(), texts(authorizer.path("allowedClients")),
                    () -> userPools.verifiedIssuingPoolId(token)).filter(userPoolId.get()::equals).isPresent();
        }
        try {
            return signatureVerifier.verifyByDiscoveryUrl(token, discoveryUrl).filter(issuer::equals).isPresent();
        } catch (JwtSignatureVerifier.JwtVerificationException e) {
            LOG.debugv("AgentCore bearer token not verified against {0}: {1}", discoveryUrl, e.getMessage());
            return false;
        }
    }

    /** The user pool whose discovery document is at {@code discoveryUrl}, Floci's URL for it or Amazon Cognito's. */
    private Optional<String> userPoolId(String discoveryUrl) {
        if (!discoveryUrl.endsWith(OPENID_CONFIGURATION)) {
            return Optional.empty();
        }
        String issuer = discoveryUrl.substring(0, discoveryUrl.length() - OPENID_CONFIGURATION.length());
        Matcher documented = USER_POOL_ISSUER.matcher(issuer);
        if (documented.matches()) {
            return Optional.of(documented.group(1));
        }
        String last = issuer.substring(issuer.lastIndexOf('/') + 1);
        return issuer.equals(userPools.getIssuer(last)) ? Optional.of(last) : Optional.empty();
    }

    private JsonNode claims(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            return null;
        }
        try {
            JsonNode claims = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
            return claims != null && claims.isObject() ? claims : null;
        } catch (RuntimeException e) {
            LOG.debugv("Unreadable JWT payload: {0}", e.getMessage());
            return null;
        }
    }

    /** Whether {@code values} has one of {@code allowed}, or no such list is set. An empty list allows none. */
    private static boolean allows(JsonNode allowed, List<String> values) {
        return !isSet(allowed) || !Collections.disjoint(texts(allowed), values);
    }

    // Not isEmpty(), which is true of a text and a number too.
    private static boolean isSet(JsonNode member) {
        return !member.isMissingNode() && !member.isNull();
    }

    /** Whether the claim a {@code CustomClaimValidationType} names has the value, or one of the values, it asks for. */
    private static boolean matches(JsonNode rule, JsonNode claims) {
        JsonNode claim = claims.path(JsonNodes.asText(rule.path("inboundTokenClaimName"), ""));
        JsonNode asked = rule.path("authorizingClaimMatchValue");
        JsonNode value = asked.path("claimMatchValue");
        List<String> values = new ArrayList<>(texts(value.path("matchValueString")));
        values.addAll(texts(value.path("matchValueStringList")));
        return switch (JsonNodes.asText(asked.path("claimMatchOperator"), "")) {
            case "EQUALS" -> claim.isString() && values.equals(texts(claim));
            case "CONTAINS", "CONTAINS_ANY" -> !Collections.disjoint(values, texts(claim));
            default -> false;
        };
    }

    private static List<String> scopes(JsonNode scope) {
        return scope.isString() ? List.of(JsonNodes.asText(scope).trim().split("\\s+")) : texts(scope);
    }

    /** The string, or the strings of the array, {@code node} is. */
    private static List<String> texts(JsonNode node) {
        if (node.isString()) {
            return List.of(JsonNodes.asText(node));
        }
        List<String> texts = new ArrayList<>();
        node.forEach(member -> {
            if (member.isString()) {
                texts.add(JsonNodes.asText(member));
            }
        });
        return texts;
    }
}
