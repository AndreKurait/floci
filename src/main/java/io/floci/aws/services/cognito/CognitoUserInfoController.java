package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Implements the Cognito hosted-UI {@code /oauth2/userInfo} endpoint. Real
 * Cognito serves this route but the SDK API does not expose it, so SDK-based
 * mocks alone are insufficient for OIDC clients that resolve a user's profile
 * via this endpoint.
 *
 * <p>Bearer access tokens are verified by the shared Cognito service verifier before
 * {@code iss} and {@code sub} are used to resolve the user. Attributes are returned
 * with their raw Cognito names (including the {@code custom:*} prefix) so downstream
 * Jackson mappings such as {@code @JsonProperty("custom:my_attribute")} resolve correctly.
 *
 * <p>The response shape mirrors real AWS Cognito: snake_case keys for OIDC
 * standard claims and string-valued {@code email_verified} /
 * {@code phone_number_verified}. The token must carry the {@code openid} scope, and
 * the scopes and the app client's {@code ReadAttributes} choose the attributes. Errors
 * are an {@code error} / {@code error_description} body and a {@code WWW-Authenticate}
 * challenge naming the realm and the error, as recorded for the endpoint.
 */
@ApplicationScoped
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class CognitoUserInfoController {

    private static final Logger LOG = Logger.getLogger(CognitoUserInfoController.class);

    private final CognitoService cognitoService;
    private final ObjectMapper objectMapper;

    @Inject
    public CognitoUserInfoController(CognitoService cognitoService, ObjectMapper objectMapper) {
        this.cognitoService = cognitoService;
        this.objectMapper = objectMapper;
    }

    @GET
    @Path("/cognito-idp/oauth2/userInfo")
    public Response userInfo(@HeaderParam("Authorization") String authorization,
                             @Context ContainerRequestContext requestContext) {
        return userInfoOf(authorization, (String) requestContext.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY));
    }

    /**
     * The user information of the Bearer token in {@code authorization}, answered as the endpoint does. A
     * {@code domainPoolId} limits the answer to tokens of that pool, as a custom domain does; an Application Load
     * Balancer names the pool of its {@code authenticate-cognito} action. The token must carry the {@code openid}
     * scope; see {@link #claimSelected} for the attributes the scopes choose.
     */
    public Response userInfoOf(String authorization, String domainPoolId) {
        if (authorization == null || authorization.isBlank()) {
            return refusal(400, "invalid_request", "Authorization header required, but missing from request",
                    domainPoolId);
        }
        if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return refusal(401, "invalid_token", "Bearer token required", domainPoolId);
        }
        String token = authorization.substring(7).trim();
        if (token.split("\\.", -1).length != 3) {
            return refusal(401, "invalid_token", "Access token format is not valid", domainPoolId);
        }
        CognitoService.VerifiedAccessToken verified;
        try {
            verified = cognitoService.verifyAccessToken(token);
        } catch (AwsException e) {
            LOG.debug("Access token verification failed", e);
            return refusal(401, "invalid_token",
                    CognitoErrors.INVALID_ACCESS_TOKEN.equals(e.getMessage()) ? "Invalid access token" : e.getMessage(),
                    domainPoolId);
        }

        String sub = verified.subject();
        String poolId = verified.poolId();
        Set<String> scopes = cognitoService.extractScopesFromToken(token);
        if (!scopes.contains("openid")) {
            return refusal(401, "invalid_token", "Access token does not contain the 'openid' scope", poolId);
        }
        if (domainPoolId != null && !domainPoolId.equals(poolId)) {
            return refusal(401, "invalid_token", "Token was not issued by the user pool of this domain", domainPoolId);
        }

        CognitoUser user;
        try {
            List<CognitoUser> matches = cognitoService.listUsers(poolId, "sub=\"" + sub + "\"");
            if (matches.isEmpty()) {
                return refusal(401, "invalid_token",
                        "Token subject does not resolve to a user in pool " + poolId, poolId);
            }
            user = matches.getFirst();
        } catch (AwsException e) {
            return refusal(e.getHttpStatus() == 404 ? 401 : e.getHttpStatus(), "invalid_token", e.getMessage(), poolId);
        }

        UserPoolClient client = cognitoService.describeUserPoolClient(verified.clientId());
        Set<String> schemaNames = CognitoStandardAttributes.merge(
                        cognitoService.describeUserPool(poolId).getSchemaAttributes()).stream()
                .map(attribute -> (String) attribute.get("Name"))
                .collect(Collectors.toSet());
        ObjectNode body = objectMapper.createObjectNode();
        Map<String, String> attrs = user.getAttributes();
        body.put("sub", attrs.getOrDefault("sub", sub));
        body.put("username", user.getUsername());
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            if (value == null || value.isEmpty() || "sub".equals(name) || !schemaNames.contains(name)) {
                continue;
            }
            if (!CognitoService.isReadableByClient(client, name) || !claimSelected(scopes, name)) {
                continue;
            }
            if ("email_verified".equals(name) || "phone_number_verified".equals(name)) {
                putVerifiedFlag(body, name, value);
            } else {
                body.put(name, value);
            }
        }
        return Response.ok(body)
                .header("Cache-Control", "no-cache, no-store, max-age=0, must-revalidate")
                .header("Pragma", "no-cache")
                .build();
    }

    /** AWS serves the endpoint on POST too, with the same answer. */
    @POST
    @Path("/cognito-idp/oauth2/userInfo")
    public Response userInfoByPost(@HeaderParam("Authorization") String authorization,
                                   @Context ContainerRequestContext requestContext) {
        return userInfo(authorization, requestContext);
    }

    /**
     * The attributes a token's scopes choose, as AWS documents them. {@code openid} alone (with no other
     * claim scope; {@code aws.cognito.signin.user.admin} has no effect) returns every attribute the client can
     * read. {@code profile} returns the profile claims and the custom attributes, {@code email} the email and
     * email_verified, and {@code phone} the phone_number and phone_number_verified; the scopes add up. Every
     * attribute is still filtered by the app client's ReadAttributes, which is applied by the caller.
     */
    private static boolean claimSelected(Set<String> scopes, String name) {
        if (!scopes.contains("profile") && !scopes.contains("email") && !scopes.contains("phone")) {
            return true;
        }
        return switch (name) {
            case "email", "email_verified" -> scopes.contains("email");
            case "phone_number", "phone_number_verified" -> scopes.contains("phone");
            default -> scopes.contains("profile")
                    && (OIDC_PROFILE_CLAIMS.contains(name) || name.startsWith("custom:"));
        };
    }

    /** The profile claims of the {@code profile} scope, as AWS's userinfo page lists them. */
    private static final List<String> OIDC_PROFILE_CLAIMS = List.of(
            "name", "family_name", "given_name", "middle_name", "nickname",
            "preferred_username", "profile", "picture", "website", "gender",
            "birthdate", "zoneinfo", "locale", "updated_at");

    private static void putVerifiedFlag(ObjectNode body, String key, String value) {
        body.put(key, "true".equalsIgnoreCase(value) ? "true" : "false");
    }

    /**
     * A refusal in the endpoint's shape: an {@code error} / {@code error_description} body and a
     * {@code WWW-Authenticate} challenge that names the realm, the pool's issuer, and the error in upper case.
     */
    private Response refusal(int status, String error, String description, String poolId) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("error", error);
        body.put("error_description", description);
        String realm = poolId == null ? "" : " realm=" + cognitoService.getIssuer(poolId) + ",";
        return Response.status(status)
                .entity(body)
                .header("WWW-Authenticate", "Bearer" + realm + " error=" + error.toUpperCase(Locale.ROOT))
                .header("Cache-Control", "no-cache, no-store, max-age=0, must-revalidate")
                .header("Pragma", "no-cache")
                .build();
    }
}
