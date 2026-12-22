package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AuthorizerPolicyEvaluator;
import io.floci.aws.services.apigateway.ExecuteApiResourceType;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Service responsible for invoking and evaluating Lambda REQUEST authorizers
 * for WebSocket $connect routes.
 *
 * Extracted from WebSocketHandler to keep the handler thin (controller responsibility)
 * and make authorizer logic independently testable.
 */
@ApplicationScoped
public class WebSocketAuthorizerService {

    private static final Logger LOG = Logger.getLogger(WebSocketAuthorizerService.class);

    private final ApiGatewayV2Service apiGatewayV2Service;
    private final LambdaService lambdaService;
    private final WebSocketProxyEventBuilder proxyEventBuilder;
    private final ObjectMapper objectMapper;
    private final AuthorizerPolicyEvaluator authorizerPolicyEvaluator;
    private final ApiGatewayIntegrationAuthorizer integrationAuthorizer;

    private final ServiceCallAuthorizer serviceCallAuthorizer;
    private final ServiceRoleCallAuthorizer serviceRoleCallAuthorizer;
    private final RegionResolver regionResolver;

    public WebSocketAuthorizerService(ApiGatewayV2Service apiGatewayV2Service,
                                      LambdaService lambdaService,
                                      WebSocketProxyEventBuilder proxyEventBuilder,
                                      ObjectMapper objectMapper,
                                      AuthorizerPolicyEvaluator authorizerPolicyEvaluator) {
        this(apiGatewayV2Service, lambdaService, proxyEventBuilder, objectMapper, authorizerPolicyEvaluator,
                null, null, null, null);
    }

    public WebSocketAuthorizerService(ApiGatewayV2Service apiGatewayV2Service,
                                      LambdaService lambdaService,
                                      WebSocketProxyEventBuilder proxyEventBuilder,
                                      ObjectMapper objectMapper,
                                      AuthorizerPolicyEvaluator authorizerPolicyEvaluator,
                                      ApiGatewayIntegrationAuthorizer integrationAuthorizer) {
        this(apiGatewayV2Service, lambdaService, proxyEventBuilder, objectMapper, authorizerPolicyEvaluator,
                null, null, null, integrationAuthorizer);
    }

    public WebSocketAuthorizerService(ApiGatewayV2Service apiGatewayV2Service,
                                      LambdaService lambdaService,
                                      WebSocketProxyEventBuilder proxyEventBuilder,
                                      ObjectMapper objectMapper,
                                      AuthorizerPolicyEvaluator authorizerPolicyEvaluator,
                                      ServiceCallAuthorizer serviceCallAuthorizer, RegionResolver regionResolver,
                                      ServiceRoleCallAuthorizer serviceRoleCallAuthorizer) {
        this(apiGatewayV2Service, lambdaService, proxyEventBuilder, objectMapper, authorizerPolicyEvaluator,
                serviceCallAuthorizer, regionResolver, serviceRoleCallAuthorizer, null);
    }

    @Inject
    public WebSocketAuthorizerService(ApiGatewayV2Service apiGatewayV2Service,
                                      LambdaService lambdaService,
                                      WebSocketProxyEventBuilder proxyEventBuilder,
                                      ObjectMapper objectMapper,
                                      AuthorizerPolicyEvaluator authorizerPolicyEvaluator,
                                      ServiceCallAuthorizer serviceCallAuthorizer, RegionResolver regionResolver,
                                      ServiceRoleCallAuthorizer serviceRoleCallAuthorizer,
                                      ApiGatewayIntegrationAuthorizer integrationAuthorizer) {
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.lambdaService = lambdaService;
        this.proxyEventBuilder = proxyEventBuilder;
        this.objectMapper = objectMapper;
        this.authorizerPolicyEvaluator = authorizerPolicyEvaluator;
        this.serviceCallAuthorizer = serviceCallAuthorizer;
        this.regionResolver = regionResolver;
        this.serviceRoleCallAuthorizer = serviceRoleCallAuthorizer;
        this.integrationAuthorizer = integrationAuthorizer;
    }

    /**
     * Result of authorizer evaluation.
     *
     * @param allowed            whether the connection is allowed
     * @param statusCode         HTTP status code to return if denied (403 for Deny, 500 for errors, 401 for missing
     *                           identity)
     * @param authorizer         what the connection's events carry as {@code requestContext.authorizer}: the
     *                           function's {@code principalId} and its {@code context}, each value as a string, as
     *                           AWS gives them. Null when no authorizer function ran
     * @param integrationLatency how long the authorizer function took, in milliseconds
     */
    public record AuthorizerResult(boolean allowed, int statusCode, Map<String, String> authorizer,
                                   long integrationLatency) {

        public static AuthorizerResult allow(Map<String, String> authorizer, long integrationLatency) {
            return new AuthorizerResult(true, 200, authorizer, integrationLatency);
        }

        public static AuthorizerResult deny() {
            return new AuthorizerResult(false, 403, null, 0);
        }

        public static AuthorizerResult unauthorized() {
            return new AuthorizerResult(false, 401, null, 0);
        }

        public static AuthorizerResult error() {
            return new AuthorizerResult(false, 500, null, 0);
        }
    }

    /**
     * Invoke the Lambda REQUEST authorizer for a $connect route.
     * Validates identity source values, invokes the authorizer Lambda,
     * and parses the policy document to determine Allow/Deny. {@code upgrade} is the upgrade request's connection: the
     * policy's condition keys come from it.
     *
     * @return AuthorizerResult indicating whether the connection is allowed
     */
    public AuthorizerResult invokeAndEvaluate(ConnectionInfo connection, String authorizerId,
                                              Map<String, List<String>> headers,
                                              Map<String, List<String>> queryParams,
                                              RequestConnection upgrade, Map<String, String> stageVariables) {
        String region = connection.getRegion();
        String apiId = connection.getApiId();
        // Fetch the authorizer model
        Authorizer authorizer = apiGatewayV2Service.getAuthorizer(region, apiId, authorizerId);

        if (!"REQUEST".equals(authorizer.getAuthorizerType())) {
            // A WebSocket API's authorizer is a REQUEST one: CreateAuthorizer gives JWT as "supported only for HTTP
            // APIs". One of another type decides nothing, so the connection is refused as for a broken authorizer.
            LOG.warnv("Authorizer {0} of WebSocket API {1} is not a REQUEST authorizer (it is {2}); refusing $connect",
                    authorizerId, apiId, authorizer.getAuthorizerType());
            return AuthorizerResult.error();
        }

        // Validate identity source expressions
        List<String> identitySources = authorizer.getIdentitySource();
        if (identitySources != null && !identitySources.isEmpty()) {
            for (String expression : identitySources) {
                if (expression.startsWith("$request.header.")) {
                    String headerName = expression.substring("$request.header.".length());
                    if (!hasHeaderValue(headers, headerName)) {
                        LOG.debugv("Missing required identity source header: {0}", headerName);
                        return AuthorizerResult.unauthorized();
                    }
                } else if (expression.startsWith("$request.querystring.")) {
                    String paramName = expression.substring("$request.querystring.".length());
                    if (!hasQueryParamValue(queryParams, paramName)) {
                        LOG.debugv("Missing required identity source query param: {0}", paramName);
                        return AuthorizerResult.unauthorized();
                    }
                }
            }
        }

        // Build the authorizer event payload
        String authorizerEventJson = proxyEventBuilder.buildAuthorizerEvent(
                connection, headers, queryParams, stageVariables);

        // Extract the Lambda function name from the authorizer URI
        String functionName = extractFunctionNameFromUri(authorizer.getAuthorizerUri());
        if (functionName == null) {
            LOG.warnv("Cannot extract function name from authorizer URI: {0}",
                    authorizer.getAuthorizerUri());
            return AuthorizerResult.error();
        }

        // The authorizer is invoked either as API Gateway itself, decided by the function policy, or as the role
        // the authorizer names, decided by that role, as for an integration with or without credentialsArn
        String methodArn = proxyEventBuilder.buildMethodArn(region, apiId, connection.getStageName());
        String credentials = authorizer.getAuthorizerCredentialsArn();
        if (!mayInvokeAuthorizer(functionName, region, apiId, authorizerId, methodArn, credentials)) {
            LOG.warnv("IAM enforcement refused the authorizer Lambda {0} for API {1}", functionName, apiId);
            return AuthorizerResult.error();
        }

        // Invoke the authorizer Lambda
        InvokeResult invokeResult;
        long started = System.nanoTime();
        try {
            String functionArn = regionResolver == null ? functionName
                    : LambdaArnUtils.functionArn(functionName, regionResolver.getPartition(), region,
                            regionResolver.getAccountId());
            if (serviceCallAuthorizer != null || serviceRoleCallAuthorizer != null) {
                String accountId = regionResolver.getAccountId();

                Decision decision;
                if (credentials == null || credentials.isBlank()
                        || integrationAuthorizer != null && callerPassthroughWithoutIdentity(credentials)) {
                    String sourceArn = AwsArnUtils.Arn.of("execute-api", region, accountId,
                            apiId + ExecuteApiResourceType.AUTHORIZER.resource(authorizerId)).toString();
                    decision = serviceCallAuthorizer.authorize("apigateway", "lambda:InvokeFunction", functionArn,
                            sourceArn, accountId);
                } else {
                    // mayInvokeAuthorizer already checked this role and target with a registered session.
                    decision = integrationAuthorizer != null && integrationAuthorizer.evaluatesRegisteredRoleSessions(credentials)
                            ? Decision.ALLOW
                            : serviceRoleCallAuthorizer.authorizeWithoutSourceContext("apigateway", credentials,
                                    "lambda:InvokeFunction", functionArn, accountId, regionResolver.getPartition());
                }
                if (decision == Decision.DENY) {
                    return AuthorizerResult.error();
                }
            }
            invokeResult = lambdaService.invokeTarget(region, functionArn,
                    authorizerEventJson.getBytes(), InvocationType.RequestResponse);
        } catch (Exception e) {
            LOG.warnv(e, "Lambda authorizer invocation failed for API {0}: {1}", apiId, e.getMessage());
            return AuthorizerResult.error();
        }
        long integrationLatency = (System.nanoTime() - started) / 1_000_000;

        // Parse the policy document
        return parseAuthorizerResponse(invokeResult, apiId, methodArn, upgrade, integrationLatency);
    }

    /**
     * Parse the authorizer Lambda response and extract the policy decision.
     */
    private AuthorizerResult parseAuthorizerResponse(InvokeResult invokeResult, String apiId, String methodArn,
                                                     RequestConnection upgrade, long integrationLatency) {
        // Check for function error
        if (invokeResult.getFunctionError() != null) {
            LOG.warnv("Lambda authorizer returned function error for API {0}: {1}",
                    apiId, invokeResult.getFunctionError());
            return AuthorizerResult.error();
        }

        byte[] payload = invokeResult.getPayload();
        if (payload == null || payload.length == 0) {
            LOG.warnv("Lambda authorizer returned empty payload for API {0}", apiId);
            return AuthorizerResult.error();
        }

        try {
            JsonNode policy = objectMapper.readTree(payload);
            JsonNode policyDocument = policy.path("policyDocument");
            if (policyDocument.isMissingNode() || policyDocument.isNull()) {
                LOG.warnv("Authorizer response missing policyDocument for API {0}", apiId);
                return AuthorizerResult.error();
            }

            if (!authorizerPolicyEvaluator.permits(policyDocument, methodArn, upgrade)) {
                return AuthorizerResult.deny();
            }

            return AuthorizerResult.allow(authorizerContext(policy), integrationLatency);
        } catch (Exception e) {
            LOG.warnv(e, "Failed to parse authorizer policy for API {0}: {1}", apiId, e.getMessage());
            return AuthorizerResult.error();
        }
    }

    /**
     * The function's {@code principalId} and {@code context}, which AWS keeps for the connection and gives each of its
     * events as {@code requestContext.authorizer}, every value as a string: a context value of {@code 5} reads
     * {@code "5"}, as AWS gives it. A context key named {@code principalId} does not replace the function's own.
     */
    private static Map<String, String> authorizerContext(JsonNode policy) {
        Map<String, String> authorizer = new LinkedHashMap<>();
        JsonNode principalId = policy.path("principalId");
        if (principalId.isValueNode() && !principalId.isNull()) {
            authorizer.put("principalId", JsonNodes.asText(principalId));
        }
        for (Map.Entry<String, JsonNode> entry : policy.path("context").properties()) {
            JsonNode value = entry.getValue();
            authorizer.putIfAbsent(entry.getKey(), value.isValueNode() ? JsonNodes.asText(value) : value.toString());
        }
        return authorizer;
    }

    /**
     * Check if a header value is present (case-insensitive header name lookup).
     */
    private boolean hasHeaderValue(Map<String, List<String>> headers, String headerName) {
        if (headers == null) return false;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(headerName)) {
                List<String> values = entry.getValue();
                return values != null && !values.isEmpty()
                        && values.get(0) != null && !values.get(0).isEmpty();
            }
        }
        return false;
    }

    /**
     * Check if a query parameter value is present.
     */
    private boolean hasQueryParamValue(Map<String, List<String>> queryParams, String paramName) {
        if (queryParams == null) return false;
        List<String> values = queryParams.get(paramName);
        return values != null && !values.isEmpty()
                && values.get(0) != null && !values.get(0).isEmpty();
    }

    /**
     * Whether API Gateway may invoke the authorizer function. An authorizer without {@code authorizerCredentialsArn},
     * or with the caller-passthrough value that names no role an authorizer can call as, is decided by the function
     * policy alone, and one with a role calls as it, which has to trust API Gateway and be allowed the invocation.
     * The source is the authorizer's own ARN
     * ({@code arn:aws:execute-api:<region>:<account>:<api-id>/authorizers/<id>}), which is what the API Gateway
     * guide has callers grant a Lambda authorizer, not the {@code $connect} route ARN the event reports as its
     * {@code methodArn}. The injected service keeps this source in the API's Region, while the function target
     * retains its own Region. The older helper-only constructor keeps its call-Region source convention.
     * A refusal fails the authorizer and prevents the function invocation and upgrade.
     */
    private boolean mayInvokeAuthorizer(String functionName, String apiRegion, String apiId, String authorizerId,
                                        String methodArn, String credentialsArn) {
        if (integrationAuthorizer == null) {
            return true;
        }
        AwsArnUtils.Arn route = AwsArnUtils.parse(methodArn);
        String region = LambdaArnUtils.invokeRegion(functionName, apiRegion);
        String sourceArn = AwsArnUtils.Arn.of("execute-api", regionResolver == null ? region : apiRegion, route.accountId(),
                apiId + ExecuteApiResourceType.AUTHORIZER.resource(authorizerId)).toString();
        String functionArn = LambdaArnUtils.functionArn(functionName, route.partition(), region, route.accountId());
        return integrationAuthorizer.mayCallWithoutCallerIdentity(credentialsArn, "lambda:InvokeFunction", functionArn,
                region, sourceArn, route.accountId());
    }

    private boolean callerPassthroughWithoutIdentity(String credentials) {
        if (!AwsArnUtils.isArnFor(credentials, "iam")) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(credentials);
        return arn.partition().equals(regionResolver.getPartition()) && arn.region().isEmpty()
                && "*".equals(arn.accountId()) && IamResourceType.USER.resource("*").equals(arn.resource());
    }

    /**
     * Extract the Lambda function name from an authorizer URI.
     * Delegates to {@link LambdaArnUtils#extractFunctionReferenceFromUri(String)}.
     */
    private String extractFunctionNameFromUri(String uri) {
        return LambdaArnUtils.extractFunctionReferenceFromUri(uri);
    }
}
