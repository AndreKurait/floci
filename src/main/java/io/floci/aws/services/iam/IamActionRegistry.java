package io.floci.aws.services.iam;

import io.floci.aws.core.common.AbstractTagsController;
import io.floci.aws.core.common.AwsProtocolClaimFilter;
import io.floci.aws.core.common.AwsQueryServiceResolver;
import io.floci.aws.core.common.IamOperation;
import io.floci.aws.core.common.IamRouteModel;
import io.floci.aws.core.common.ProtocolClaim;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.SignedServiceRoute;
import io.floci.aws.core.common.V1TagsController;
import io.floci.aws.core.common.WireProtocol;
import io.floci.aws.services.account.AccountController;
import io.floci.aws.services.account.AccountRegionActions;
import io.floci.aws.services.amazonmq.AmazonMqConfigurationController;
import io.floci.aws.services.apigateway.ApiGatewayController;
import io.floci.aws.services.appconfig.AppConfigDataController;
import io.floci.aws.services.batch.BatchController;
import io.floci.aws.services.batch.BatchSchedulingPolicyTarget;
import io.floci.aws.services.cloudfront.CloudFrontController;
import io.floci.aws.services.cloudfront.CloudFrontFunctionTestController;
import io.floci.aws.services.cloudfront.CloudFrontFunctionTestRoute;
import io.floci.aws.services.eks.EksController;
import io.floci.aws.services.iot.IotController;
import io.floci.aws.services.lambda.LambdaRuntimeManagementController;
import io.floci.aws.services.route53.Route53Controller;
import io.floci.aws.services.s3.S3BucketSubresources;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3tables.S3TablesController;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Maps (credentialScope, httpMethod, requestPath) → IAM action string.
 *
 * For Query-protocol services (SQS, SNS, IAM, STS, ...) the Action form
 * parameter, or the controller's Operation fallback, is mapped directly to
 * {@code <service>:<Action>}.
 *
 * For REST-JSON services a request is the operation whose route in botocore's model it matches
 * ({@link IamRestRoutes}), when Floci can check that operation as AWS does.
 */
@ApplicationScoped
public class IamActionRegistry {

    private static final Map<String, String> BATCH_POLICY_ACTIONS = Map.of(
            "createSchedulingPolicy", "batch:CreateSchedulingPolicy",
            "deleteSchedulingPolicy", "batch:DeleteSchedulingPolicy",
            "describeSchedulingPolicies", "batch:DescribeSchedulingPolicies",
            "listSchedulingPolicies", "batch:ListSchedulingPolicies",
            "updateSchedulingPolicy", "batch:UpdateSchedulingPolicy");


    private static final Map<String, String> MQ_CONFIGURATION_ACTIONS = Map.of(
            "createConfiguration", "mq:CreateConfiguration",
            "describeConfiguration", "mq:DescribeConfiguration",
            "updateConfiguration", "mq:UpdateConfiguration",
            "deleteConfiguration", "mq:DeleteConfiguration",
            "describeConfigurationRevision", "mq:DescribeConfigurationRevision",
            "listConfigurationRevisions", "mq:ListConfigurationRevisions",
            "listConfigurations", "mq:ListConfigurations");

    private static final Map<String, String> ROUTE53_ACTIONS = Map.of(
            "testDnsAnswer", "route53:TestDNSAnswer",
            "createReusableDelegationSet", "route53:CreateReusableDelegationSet",
            "getReusableDelegationSet", "route53:GetReusableDelegationSet",
            "listReusableDelegationSets", "route53:ListReusableDelegationSets",
            "deleteReusableDelegationSet", "route53:DeleteReusableDelegationSet");

    private static final Map<String, String> S3TABLES_METRICS_ACTIONS = Map.of(
            "putTableBucketMetricsConfiguration", "s3tables:PutTableBucketMetricsConfiguration",
            "getTableBucketMetricsConfiguration", "s3tables:GetTableBucketMetricsConfiguration",
            "deleteTableBucketMetricsConfiguration", "s3tables:DeleteTableBucketMetricsConfiguration");

    private static final Logger LOG = Logger.getLogger(IamActionRegistry.class);

    private final IamRestRoutes restRoutes;

    public IamActionRegistry() {
        this(IamRestRoutes.vendored());
    }

    IamActionRegistry(IamRestRoutes restRoutes) {
        this.restRoutes = restRoutes;
    }

    /**
     * A route and the action it is checked as. A rule naming a query parameter matches only a request
     * carrying it with that value, as {@code GET /layers?find=LayerVersion} is GetLayerVersionByArn
     * where {@code GET /layers} is ListLayers.
     */
    private record ActionRule(String service, String method, Pattern pathPattern, String queryParameter,
                              String queryValue, String action) {

        boolean matches(String scope, String requestMethod, String path, ContainerRequestContext ctx) {
            return service.equals(scope) && method.equals(requestMethod) && pathPattern.matcher(path).find()
                    && (queryParameter == null
                    || queryValue.equals(ctx.getUriInfo().getQueryParameters().getFirst(queryParameter)));
        }
    }

    /** The routes the registry checks as an action of its own, each a rule of the scope it serves. */
    private static final List<ActionRule> RULES = List.of(
        rule("iot", "DELETE", "^/jobs/[^/]+/?$", "iot:DeleteJob"),
        rule("batch", "POST", "^/v1/createschedulingpolicy$", "batch:CreateSchedulingPolicy"),
        rule("batch", "POST", "^/v1/deleteschedulingpolicy$", "batch:DeleteSchedulingPolicy"),
        rule("batch", "POST", "^/v1/describeschedulingpolicies$", "batch:DescribeSchedulingPolicies"),
        rule("batch", "POST", "^/v1/listschedulingpolicies$", "batch:ListSchedulingPolicies"),
        rule("batch", "POST", "^/v1/updateschedulingpolicy$", "batch:UpdateSchedulingPolicy")
    );

    private static ActionRule rule(String service, String method, String path, String action) {
        return rule(service, method, path, null, null, action);
    }

    private static ActionRule rule(String service, String method, String path, String queryParameter,
                                   String queryValue, String action) {
        return new ActionRule(service, method, Pattern.compile(path, Pattern.CASE_INSENSITIVE), queryParameter,
                queryValue, action);
    }

    /**
     * Whether the request is an S3 Control one: the route it matches is the {@code s3control} model's. A denial then
     * answers in S3 Control's own REST-XML envelope, the only one the s3control SDK deserializers read (issue #557),
     * so the route decides the shape and not the action. A request whose route cannot be read, which only a synthetic
     * context is, is not a control one.
     */
    public static boolean isS3ControlRequest(String credentialScope, ContainerRequestContext ctx) {
        if (!"s3".equals(credentialScope) || ctx.getMethod() == null || ctx.getUriInfo() == null
                || ctx.getUriInfo().getRequestUri() == null) {
            return false;
        }
        return matchedRoute(IamRestRoutes.vendored(), credentialScope, ctx)
                .map(match -> "s3control".equals(match.model())).orElse(false);
    }

    /**
     * Resolves the IAM action for an incoming request.
     *
     * For Query-protocol requests the action comes from {@code Action} or
     * {@code Operation} (e.g. {@code sqs:SendMessage}). REST requests never
     * read these caller-controlled fields as an IAM action.
     *
     * For JSON 1.1 protocol the action comes from {@code X-Amz-Target}
     * (e.g. {@code DynamoDB_20120810.PutItem} → {@code dynamodb:PutItem}).
     *
     * For REST-JSON services the action is that of the operation whose botocore route the request
     * matches.
     *
     * Returns {@code null} when the action is unknown (caller treats this as ALLOW).
     */
    public String resolve(String credentialScope, ContainerRequestContext ctx) {
        // REST requests with Action or Operation fields are still checked by their method and path.
        if (isQueryRequest(ctx)) {
            String queryAction = queryAction(ctx);
            if (queryAction != null && !queryAction.isBlank()) {
                return IamAuthorizedActions.actionFor(credentialScope, queryAction);
            }
        }

        // JSON 1.1: X-Amz-Target → the action AWS checks for the operation it names
        String operationName = targetOperation(ctx);
        if (operationName != null) {
            return resolveOperation(credentialScope, operationName, ctx);
        }

        return resolveRoute(credentialScope, ctx);
    }

    /** The operation a JSON request's {@code X-Amz-Target} names, the part after its last dot; null without one. */
    public static String targetOperation(ContainerRequestContext ctx) {
        String target = ctx.getHeaderString("X-Amz-Target");
        return target != null && target.contains(".") ? target.substring(target.lastIndexOf('.') + 1) : null;
    }

    /**
     * The action for a dispatched operation. One AWS authorizes by what its request's parts each do (a DynamoDB
     * PartiQL statement by its verb) is checked as the actions the request-resources table gives those parts.
     */
    public String resolveOperation(String credentialScope, String operationName, ContainerRequestContext ctx) {
        // Resource Groups Tagging signs as tagging, but its permission namespace is tag.
        String namespace = "tagging".equals(credentialScope) ? "tag" : credentialScope;
        return IamAuthorizedActions.actionFor(namespace, operationName);
    }

    /** The serving method identifies these actions even when path encoding or matrix parameters vary. */
    public String resolveMatchedRoute(String credentialScope, ResourceInfo resourceInfo,
                                       ContainerRequestContext request) {
        if ("batch".equals(credentialScope) && resourceInfo != null
                && resourceInfo.getResourceClass() != null && resourceInfo.getResourceMethod() != null) {
            if (BatchController.class.isAssignableFrom(resourceInfo.getResourceClass())) {
                return BATCH_POLICY_ACTIONS.get(resourceInfo.getResourceMethod().getName());
            }
            if (V1TagsController.class.isAssignableFrom(resourceInfo.getResourceClass())
                    && BatchSchedulingPolicyTarget.isPolicySelector(BatchSchedulingPolicyTarget.taggedArn(request))) {
                return switch (resourceInfo.getResourceMethod().getName()) {
                    case "listTags" -> "batch:ListTagsForResource";
                    case "tagResourcePost" -> "batch:TagResource";
                    case "untagResource" -> "batch:UntagResource";
                    default -> null;
                };
            }
        }
        return resolveMatchedRoute(credentialScope, resourceInfo);
    }

    public String resolveMatchedRoute(String credentialScope, ResourceInfo resourceInfo) {
        if ("s3express".equals(credentialScope)) {
            return resolveMatchedRoute("s3", resourceInfo);
        }
        if (resourceInfo == null || resourceInfo.getResourceClass() == null) {
            return null;
        }
        if ("mq".equals(credentialScope) && resourceInfo != null
                && AmazonMqConfigurationController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null) {
            return MQ_CONFIGURATION_ACTIONS.get(resourceInfo.getResourceMethod().getName());
        }
        if ("apigateway".equals(credentialScope) && resourceInfo != null
                && ApiGatewayController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null
                && "importDocumentationParts".equals(resourceInfo.getResourceMethod().getName())) {
            return "apigateway:PUT";
        }
        if ("apigateway".equals(credentialScope) && resourceInfo != null
                && ApiGatewayController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null
                && "testInvokeMethod".equals(resourceInfo.getResourceMethod().getName())) {
            return "apigateway:POST";
        }
        if ("iot".equals(credentialScope) && resourceInfo != null
                && IotController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null
                && "deleteJob".equals(resourceInfo.getResourceMethod().getName())) {
            return "iot:DeleteJob";
        }
        if ("eks".equals(credentialScope) && resourceInfo != null
                && EksController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null
                && "listAccessPolicies".equals(resourceInfo.getResourceMethod().getName())) {
            return "eks:ListAccessPolicies";
        }
        if ("apigateway".equals(credentialScope) && resourceInfo != null
                && ApiGatewayController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null
                && ("getModelTemplate".equals(resourceInfo.getResourceMethod().getName())
                || "getV2ModelTemplate".equals(resourceInfo.getResourceMethod().getName()))) {
            return "apigateway:GET";
        }
        if ("cloudfront".equals(credentialScope) && resourceInfo != null
                && CloudFrontController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null) {
            String action = switch (resourceInfo.getResourceMethod().getName()) {
                case "getFieldLevelEncryption" -> "cloudfront:GetFieldLevelEncryption";
                case "getFieldLevelEncryptionConfig" -> "cloudfront:GetFieldLevelEncryptionConfig";
                case "getFieldLevelEncryptionProfile" -> "cloudfront:GetFieldLevelEncryptionProfile";
                case "getFieldLevelEncryptionProfileConfig" -> "cloudfront:GetFieldLevelEncryptionProfileConfig";
                default -> null;
            };
            if (action != null) {
                return action;
            }
        }
        if ("s3tables".equals(credentialScope) && resourceInfo != null
                && S3TablesController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null) {
            return S3TABLES_METRICS_ACTIONS.get(resourceInfo.getResourceMethod().getName());
        }
        if ("lambda".equals(credentialScope) && resourceInfo != null
                && LambdaRuntimeManagementController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null) {
            return switch (resourceInfo.getResourceMethod().getName()) {
                case "getRuntimeManagementConfig" -> "lambda:GetRuntimeManagementConfig";
                case "putRuntimeManagementConfig" -> "lambda:PutRuntimeManagementConfig";
                default -> null;
            };
        }
        if ("cloudfront".equals(credentialScope) && resourceInfo != null
                && CloudFrontFunctionTestController.class.equals(resourceInfo.getResourceClass())) {
            return "cloudfront:TestFunction";
        }
        if ("account".equals(credentialScope) && resourceInfo != null
                && AccountController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null) {
            return AccountRegionActions.forMethod(resourceInfo.getResourceMethod().getName());
        }
        if ("appconfig".equals(credentialScope) && resourceInfo != null
                && AppConfigDataController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null) {
            // GetLatestConfiguration uses an internal route to avoid an S3 bucket-name collision.
            return switch (resourceInfo.getResourceMethod().getName()) {
                case "startConfigurationSession" -> "appconfig:StartConfigurationSession";
                case "getLatestConfiguration" -> "appconfig:GetLatestConfiguration";
                default -> null;
            };
        }
        if ("route53".equals(credentialScope) && resourceInfo != null
                && Route53Controller.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null) {
            return ROUTE53_ACTIONS.get(resourceInfo.getResourceMethod().getName());
        }
        if ("cloudfront".equals(credentialScope) && resourceInfo != null
                && CloudFrontController.class.equals(resourceInfo.getResourceClass())
                && resourceInfo.getResourceMethod() != null
                && "updateOriginAccessControl".equals(resourceInfo.getResourceMethod().getName())) {
            return "cloudfront:UpdateOriginAccessControl";
        }
        IamOperation iamOperation = iamOperation(credentialScope, resourceInfo);
        return iamOperation == null ? null
                : IamAuthorizedActions.actionFor(iamOperation.namespace(), iamOperation.operation());
    }

    /**
     * The operation, as {@code <namespace>:<Operation>}, of a request JAX-RS matched to a route whose method or
     * controller names the generated IAM operation it serves; null when neither does, or names another namespace.
     * One authorized as its own name under another namespace is that namespace's ({@link #operationOf}).
     */
    public String matchedRouteOperation(String credentialScope, ResourceInfo resourceInfo) {
        IamOperation iamOperation = iamOperation(credentialScope, resourceInfo);
        return iamOperation == null ? null : operationOf(iamOperation.namespace(), iamOperation.operation(),
                IamAuthorizedActions.actionFor(iamOperation.namespace(), iamOperation.operation()));
    }

    /**
     * The operation, as {@code <namespace>:<Operation>}, a request of {@code operation} served under
     * {@code namespace} and checked as {@code action} calls: under the action's namespace when the action is the
     * operation's own name there, as the Jobs data plane's StartCommandExecution, served under {@code iotjobsdata},
     * is {@code iot:StartCommandExecution}, whose request resources are iot's commands and things; under
     * {@code namespace} otherwise.
     */
    public static String operationOf(String namespace, String operation, String action) {
        return IamAuthorizedActions.authorizingNamespace(namespace, operation, action) + ":" + operation;
    }

    private static IamOperation iamOperation(String credentialScope, ResourceInfo resourceInfo) {
        if (resourceInfo == null || resourceInfo.getResourceClass() == null) {
            return null;
        }
        IamOperation iamOperation = resourceInfo.getResourceMethod() == null ? null
                : resourceInfo.getResourceMethod().getAnnotation(IamOperation.class);
        if (iamOperation == null) {
            iamOperation = resourceInfo.getResourceClass().getAnnotation(IamOperation.class);

        }
        return iamOperation == null || !credentialScope.equals(iamOperation.namespace()) ? null : iamOperation;
    }

    /**
     * The scope a request Floci serves under {@code credentialScope} is checked under: the signing name AWS signs its
     * model's requests with, where the scope is a vendored model's own name the routes file does not route
     * ({@link IamRestRoutes#signedScope}), and the scope itself otherwise.
     */
    public String routedScope(String credentialScope) {
        return restRoutes.signedScope(credentialScope);
    }

    /**
     * The action of a REST request, from its method and path alone. A REST request is the operation
     * whose route it reached, so neither an {@code X-Amz-Target} header nor a Query {@code Action}
     * field may name another one: a caller could attach either to have the call checked as an
     * action they hold. The path is matched as sent, still percent-encoded, which is the form the
     * router matched: decoded, an encoded {@code /} inside a parameter splits it into two segments,
     * so its route would not match and the call would pass as an unknown action. It is read
     * from the request URI because RESTEasy Reactive does not serve {@code UriInfo.getPath(false)}.
     *
     * <p>The request is the operation whose route, in botocore's model of its service, it
     * matches, and is checked as that operation's action for the request's method
     * ({@link IamAuthorizedActions#actionFor(String, String, String)}): the one a request naming the operation
     * is checked as, or, for an operation AWS authorizes by method as it does API Gateway's management API,
     * {@code apigateway:PUT} for a PUT. That is when Floci can check it as AWS does ({@code checkedAsAws}). One
     * it cannot is left unmapped rather than checked on {@code *}, which would refuse a grant scoped to the
     * resource AWS checks it on. A request a route filter moved under an internal prefix is matched on its
     * path without the prefix ({@link #withoutInternalPrefix}), the path the model gives it. Returns {@code null}
     * when nothing maps the request (caller treats this as ALLOW).
     */
    public String resolveRoute(String credentialScope, ContainerRequestContext ctx) {
        if ("s3express".equals(credentialScope)) {
            return resolveRoute("s3", ctx);
        }
        if ("cloudfront".equals(credentialScope) && CloudFrontFunctionTestRoute.matches(ctx)) {
            return "cloudfront:TestFunction";
        }
        String method = routedMethod(ctx);
        // Matched on the path the router dispatched on, as every scope is: S3 too, whose key of slashes alone
        // S3SlashOnlyKeyFilter rewrites escaped (PUT /bucket// writes the key "/"), and whose own reading of a key,
        // which keeps the slashes it was sent with, names the object (RequestPathLabels).
        String path = routedPath(ctx);
        if ("s3".equals(credentialScope) && !isS3ControlRequest(credentialScope, ctx)) {
            String dispatched = resolveS3SubResourceAction(method, ctx);
            if (dispatched != null) {
                return dispatched;
            }
        }

        for (ActionRule rule : RULES) {
            if (rule.matches(credentialScope, method, path, ctx)) {
                return rule.action();
            }
        }
        MultivaluedMap<String, String> query = ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters();
        Optional<IamRestRoutes.Match> match = restRoutes.match(credentialScope, method, withoutInternalPrefix(ctx, path),
                query, movedUnderPrefix(ctx), ctx.getHeaders(), routedLabels(ctx))
                .filter(found -> ofRouteModel(found, ctx));
        if (match.isPresent()) {
            String action = IamAuthorizedActions.actionFor(credentialScope, match.get().operation(), method,
                    match.get().model(), query);
            if (checkedAsAws(credentialScope, match.get().operation(), action)) {
                return action;
            }
        }

        LOG.debugv("No action mapping for {0} {1} {2} — defaulting to ALLOW", credentialScope, method, path);
        return null;
    }

    /** A REST model's explicit denial status, retaining the protocol default when none is modelled. */
    public static int accessDeniedStatus(String credentialScope, int fallback) {
        return IamRestRoutes.vendored().accessDeniedStatus(credentialScope, fallback);
    }

    /** As {@link #accessDeniedStatus(String, int)}, by the model whose route the request matches, when it does one. */
    public static int accessDeniedStatus(String credentialScope, ContainerRequestContext ctx, int fallback) {
        IamRestRoutes routes = IamRestRoutes.vendored();
        return matchedRoute(routes, credentialScope, ctx)
                .map(match -> routes.accessDeniedStatus(credentialScope, match, fallback))
                .orElseGet(() -> routes.accessDeniedStatus(credentialScope, fallback));
    }

    /**
     * The value a REST request's path gives each label of the vendored route it matches, decoded, by the label's
     * name; empty when it matches none. {@link RequestResources} reads a member the table of request resources
     * locates in the path from them, as {@link #resolveRoute} matches the route.
     */
    public static Map<String, String> pathLabels(String credentialScope, ContainerRequestContext ctx) {
        IamRestRoutes routes = IamRestRoutes.vendored();
        if (credentialScope == null || !routes.routes(credentialScope)) {
            return Map.of();
        }
        return matchedRoute(routes, credentialScope, ctx).map(IamRestRoutes.Match::labels).orElse(Map.of());
    }

    /**
     * Whether a request of the credential scope is taken by a route of a model AWS documents on a page of its own
     * rather than in botocore, as Glue's Iceberg REST endpoint is: such a request is another API's, Apache Iceberg's
     * REST catalog, so its body carries none of its operation's members, and one it gives was added by the caller. The
     * route's own path and query may carry them (S3 Tables' {@code {prefix}}), as {@link #routeMembers} says.
     */
    public static boolean takenByDocumentedRoute(String credentialScope, ContainerRequestContext ctx) {
        IamRestRoutes routes = IamRestRoutes.vendored();
        return credentialScope != null && routes.documents(credentialScope)
                && matchedRoute(routes, credentialScope, ctx).map(IamRestRoutes.Match::documented).orElse(false);
    }

    /**
     * How a request of the credential scope a documented model's route takes is refused: in the error its model's
     * definition answers a 403 with, as AWS refuses a request to Glue's Iceberg REST endpoint. Empty for any other
     * request, and for one whose model's block gives no refusal.
     */
    public static Optional<DocumentedAccessDenied> documentedAccessDenied(String credentialScope,
                                                                          ContainerRequestContext ctx) {
        IamRestRoutes routes = IamRestRoutes.vendored();
        if (credentialScope == null || !routes.documents(credentialScope)) {
            return Optional.empty();
        }
        return matchedRoute(routes, credentialScope, ctx).filter(IamRestRoutes.Match::documented)
                .flatMap(match -> routes.documentedAccessDenied(match.model()));
    }

    /**
     * The botocore operation whose vendored route a REST request of the credential scope matches, as
     * {@link #resolveRoute} matches it, whether or not an action maps it: S3's {@code DeleteObjects}, which AWS checks
     * as {@code s3:DeleteObject} on each object it names, maps none. Empty when the request matches no route.
     */
    public static Optional<String> routeOperation(String credentialScope, ContainerRequestContext ctx) {
        IamRestRoutes routes = IamRestRoutes.vendored();
        if (credentialScope == null || !routes.routes(credentialScope)) {
            return Optional.empty();
        }
        return matchedRoute(routes, credentialScope, ctx).map(IamRestRoutes.Match::operation);
    }

    /**
     * The botocore model, by its client's name, whose vendored route a REST request of the credential scope matches,
     * as {@link #resolveRoute} matches it, and that route's operation. Empty when the request matches no route.
     */
    public Optional<ModelOperation> routeModelOperation(String credentialScope, ContainerRequestContext ctx) {
        if (credentialScope == null || !restRoutes.routes(credentialScope)) {
            return Optional.empty();
        }
        return matchedRoute(restRoutes, credentialScope, ctx)
                .map(match -> new ModelOperation(match.model(), match.operation()));
    }

    /** A botocore model, by its client's name, and one of its operations. */
    public record ModelOperation(String model, String operation) {
    }

    /**
     * The vendored route of the credential scope a request's method, path and query match, as {@link #resolveRoute}
     * matches it.
     */
    private static Optional<IamRestRoutes.Match> matchedRoute(IamRestRoutes routes, String credentialScope,
                                                              ContainerRequestContext ctx) {
        if (credentialScope == null || ctx.getMethod() == null || ctx.getUriInfo() == null
                || ctx.getUriInfo().getRequestUri() == null) {
            return Optional.empty();
        }
        return routes.match(credentialScope, routedMethod(ctx), withoutInternalPrefix(ctx, routedPath(ctx)),
                ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters(), movedUnderPrefix(ctx),
                ctx.getHeaders(), routedLabels(ctx)).filter(match -> ofRouteModel(match, ctx));
    }

    /**
     * The model whose routes alone are the operations a controller serves ({@link IamRouteModel}): empty for a
     * controller any route of its credential scope's models may match a request to, and for none.
     */
    public static Optional<String> routeModel(Class<?> resourceClass) {
        IamRouteModel model = resourceClass == null ? null : resourceClass.getAnnotation(IamRouteModel.class);
        return model == null ? Optional.empty() : Optional.of(model.value());
    }

    /**
     * Whether a route a request matches is one it may be authorized as: one of the model whose routes alone are the
     * operations of the controller the router dispatched it to ({@link #routeModel}), or any for another controller.
     * Amazon Managed Service for Prometheus's control-plane {@code GET /workspaces/{workspaceId}}, whose label spans
     * the slashes of a path moved under an internal prefix, matches a data-plane path no Prometheus-compatible API is
     * served on; that request is no DescribeWorkspace.
     */
    private static boolean ofRouteModel(IamRestRoutes.Match match, ContainerRequestContext ctx) {
        ResteasyReactiveRequestContext request = ResteasyRequests.of(ctx);
        Class<?> target = request == null || request.getTarget() == null ? null
                : request.getTarget().getResourceClass();
        return routeModel(target).map(model -> model.equals(match.model())).orElse(true);
    }

    /**
     * Whether the path of a request sent to the URI {@code uriInfo} gives is one of the credential scope's vendored
     * model, whatever method it is sent with: matched still percent-encoded, so an encoded {@code /} stays inside
     * its label and an unencoded one ends it. True for a scope whose routes are not vendored, which the model
     * cannot answer for.
     */
    public static boolean modelRoutes(String credentialScope, UriInfo uriInfo) {
        IamRestRoutes routes = IamRestRoutes.vendored();
        return !routes.routes(credentialScope)
                || routes.takesPath(credentialScope, sentPath(uriInfo), uriInfo.getQueryParameters());
    }

    /**
     * Whether a request of the method sent to the URI {@code uriInfo} gives is a route of the credential scope's
     * vendored model, its path matched as {@link #modelRoutes(String, UriInfo)} matches it. True for a scope whose
     * routes are not vendored.
     */
    public static boolean modelRoutes(String credentialScope, String method, UriInfo uriInfo) {
        IamRestRoutes routes = IamRestRoutes.vendored();
        return !routes.routes(credentialScope)
                || routes.takesRoute(credentialScope, method, sentPath(uriInfo), uriInfo.getQueryParameters());
    }

    /**
     * Whether a route of the credential scope, of any method, takes the path and query of a REST request, matched as
     * {@link #routeModelOperation} matches the request's own. False for a scope whose routes are not vendored.
     */
    public boolean takesPath(String credentialScope, ContainerRequestContext ctx) {
        return restRoutes.takesPath(credentialScope, withoutInternalPrefix(ctx, routedPath(ctx)),
                ctx.getUriInfo().getQueryParameters(), movedUnderPrefix(ctx), ctx.getHeaders(), routedLabels(ctx));
    }

    /**
     * Whether a route of the credential scope gives a REST request's method on its path: the request's own
     * ({@link #routeModelOperation}), or one that needs a query or a header the request does not carry, as S3's
     * {@code POST} on {@code /{Bucket}} does, where a browser's form is posted too.
     */
    public boolean givesMethod(String credentialScope, ContainerRequestContext ctx) {
        return routeModelOperation(credentialScope, ctx).isPresent()
                || restRoutes.givesMethod(credentialScope, routedMethod(ctx),
                        withoutInternalPrefix(ctx, routedPath(ctx)), movedUnderPrefix(ctx));
    }

    /** Keep the modeled operation when AWS authorizes its route under a different action name. */
    public String operationForRoute(String credentialScope, String action, ContainerRequestContext ctx) {
        if (credentialScope == null || action == null) {
            return action;
        }
        String method = routedMethod(ctx);
        MultivaluedMap<String, String> query = ctx.getUriInfo() == null ? null : ctx.getUriInfo().getQueryParameters();
        return restRoutes.match(credentialScope, method, withoutInternalPrefix(ctx, routedPath(ctx)), query,
                        movedUnderPrefix(ctx), ctx.getHeaders(), routedLabels(ctx))
                .filter(match -> ofRouteModel(match, ctx))
                .filter(match -> action.equals(IamAuthorizedActions.actionFor(credentialScope, match.operation(),
                        method, match.model(), query)))
                .map(match -> operationOf(credentialScope, match.operation(), action))
                .orElse(action);
    }

    /**
     * The vendored route a request of an operation matched: the member locations of a generated alternative route
     * ({@code located}; absent entries keep the operation's model locations) and the botocore model whose route it is
     * ({@code model}), which tells apart the clients of an operation several serve, with the API version of that model
     * the route is of ({@code apiVersion}): its latest, or an older one an SDK built on it still sends, which the rows
     * of the generated table read for its API alone name, the key the generated tables give that API version under
     * ({@code modelKey}): the model's name for its latest, {@code <model>@<apiVersion>} for an older one, whether the
     * model is one AWS documents on a page of its own ({@code documented}), whose request carries the operation's
     * members only where its route locates them, the actions every request of the route needs besides its
     * operation's ({@code companions}), as the page documenting its model lists them, each on resources of the types
     * the Service Reference gives it; none for most, and whether the operation's body is a payload of its caller's
     * ({@code rawBody}: Lambda's Invoke, the IoT data plane's Publish) rather than a document of its members.
     */
    public record RouteMembers(Map<String, String> located, String model, String apiVersion, String modelKey,
                               boolean documented, List<IamAuthorizedActions.Companion> companions,
                               boolean rawBody) {
        /**
         * A position of a route's JSON body a member is located at: {@code body} and the keys leading to it, each
         * after a dot ({@code body.source.namespace}), the keys in its group.
         */
        public static final Pattern BODY_POSITION = Pattern.compile("body((?:\\.[A-Za-z0-9_-]+)+)");
        static final RouteMembers NONE = new RouteMembers(Map.of(), null, null, null, false, List.of(),
                false);
    }

    /**
     * Whether a REST request of the credential scope is taken alike by the routes of two operations, none outranking
     * the other, as one naming two of S3's sub-resources is ({@code PUT /bucket?cors&policy}): no botocore client
     * sends one, and it runs as whichever its handler picks, so no one action covers it.
     */
    public static boolean ambiguousRoute(String credentialScope, ContainerRequestContext ctx) {
        if ("s3express".equals(credentialScope)) {
            return ambiguousRoute("s3", ctx);
        }
        if (credentialScope == null || ctx.getMethod() == null || ctx.getUriInfo() == null
                || ctx.getUriInfo().getRequestUri() == null) {
            return false;
        }
        String path = routedPath(ctx);
        return IamRestRoutes.vendored().ambiguous(credentialScope, routedMethod(ctx),
                withoutInternalPrefix(ctx, path), ctx.getUriInfo().getQueryParameters(), movedUnderPrefix(ctx),
                ctx.getHeaders(), routedLabels(ctx));
    }

    /** The latest API version of a botocore model AWS gives REST routes; null for any other. */
    public static String restApiVersion(String model) {
        return IamRestRoutes.vendored().apiVersion(model);
    }

    /** The route a request of the operation matches, {@link RouteMembers#NONE} for one it matches none of. */
    public static RouteMembers routeMembers(String operation, ContainerRequestContext ctx) {
        int separator = operation.indexOf(':');
        if (separator < 0 || ctx.getMethod() == null || ctx.getUriInfo() == null
                || ctx.getUriInfo().getRequestUri() == null) {
            return RouteMembers.NONE;
        }
        return IamRestRoutes.vendored().matchOperation(operation, routedMethod(ctx),
                        withoutInternalPrefix(ctx, routedPath(ctx)), ctx.getUriInfo().getQueryParameters(),
                        movedUnderPrefix(ctx), ctx.getHeaders(), routedLabels(ctx))
                .map(match -> new RouteMembers(match.located(), match.model(), match.apiVersion(), match.modelKey(),
                        match.documented(), match.companions(), match.rawBody()))
                .orElse(RouteMembers.NONE);
    }

    /**
     * Whether a request of the operation is checked on the resources AWS checks its action on: those its request
     * names, which the vendored request resources read for the operation ({@link RequestResources#reads}), or
     * {@code *} when AWS authorizes the action on no resource type ({@link IamAuthorizedActions#actsOnNoResourceType}),
     * so none of the resources in the request's path is needed.
     */
    private static boolean checkedAsAws(String credentialScope, String operation, String action) {
        return RequestResources.reads(operationOf(credentialScope, operation, action))
                || IamAuthorizedActions.actsOnNoResourceType(action);
    }

    /**
     * The path the router matched, relative to the application root. A request no filter rewrote is matched
     * on its normalized path, still percent-encoded but with encoded unreserved characters such as {@code %2E}
     * decoded and dot segments removed, so {@code /functions/x/%2E%2E/fn} is {@code /functions/fn}; a request
     * a filter rewrote is matched on its new path decoded once, which stays percent-encoded when the filter escaped
     * it first ({@code RequestUriRewrite}, as {@link SignedServiceRoute} does). {@link #sentPath} for a synthetic
     * context.
     */
    static String rawPath(ContainerRequestContext ctx) {
        ResteasyReactiveRequestContext request = ResteasyRequests.of(ctx);
        return request == null ? sentPath(ctx.getUriInfo()) : rooted(request.getPathWithoutPrefix());
    }

    /**
     * The request path relative to the application root, as {@link UriInfo#getPath()} gives it, but
     * still percent-encoded.
     */
    static String sentPath(UriInfo uriInfo) {
        String path = uriInfo.getRequestUri().getRawPath();
        String base = uriInfo.getBaseUri().getRawPath();
        if (base != null && base.length() > 1 && path.startsWith(base)) {
            path = path.substring(base.length() - 1);
        }
        return rooted(path);
    }

    /**
     * {@link #rawPath} decoded: the path {@link UriInfo#getPath()} would give for the route the router
     * matched. {@link UriInfo#getPath()} itself for a synthetic context.
     */
    public static String decodedPath(ContainerRequestContext ctx) {
        ResteasyReactiveRequestContext request = ResteasyRequests.of(ctx);
        if (request == null) {
            return ctx.getUriInfo().getPath();
        }
        String path = request.getPathWithoutPrefix();
        boolean rewritten = !request.getPath().equals(request.serverRequest().getRequestNormalisedPath());
        return rooted(rewritten ? path : URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8));
    }

    private static String rooted(String path) {
        return path.startsWith("/") ? path : "/" + path;
    }

    /**
     * {@link #rawPath} without a trailing slash: the router matches {@code /clusters/} as {@code /clusters},
     * so a route ending at its last segment has to match it too, or the request would pass as an
     * unknown action.
     */
    public static String routedPath(ContainerRequestContext ctx) {
        return withoutTrailingSlash(rawPath(ctx));
    }

    /**
     * The path a request was routed at, as {@link #resolveRoute} matches it: as sent, without a trailing slash and
     * without the internal prefix a route filter moved it under; null for a context that gives no path.
     */
    public static String matchedPath(ContainerRequestContext ctx) {
        if (ResteasyRequests.of(ctx) == null
                && (ctx.getUriInfo() == null || ctx.getUriInfo().getRequestUri() == null)) {
            return null;
        }
        return withoutInternalPrefix(ctx, routedPath(ctx));
    }

    /**
     * The path without the internal prefix a route filter moved the request under ({@link SignedServiceRoute}), which
     * is the path the service's model gives the operation and the vendored routes hold; the path itself when it was
     * moved under none.
     */
    static String withoutInternalPrefix(ContainerRequestContext ctx, String path) {
        return SignedServiceRoute.internalPrefix(ctx)
                .filter(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"))
                .map(prefix -> path.length() == prefix.length() ? "/" : path.substring(prefix.length()))
                .orElse(path);
    }

    /**
     * Whether a route filter moved the request under an internal prefix, so its path is matched on the model's routes
     * without the prefix and a label may span the slashes it was sent with unencoded.
     */
    private static boolean movedUnderPrefix(ContainerRequestContext ctx) {
        return SignedServiceRoute.internalPrefix(ctx).isPresent();
    }

    /**
     * The values the router gave the path parameters of the method it dispatched the request to, which tell apart the
     * vendored routes the request matches ({@link IamRestRoutes#match}); none for a request it has not dispatched. Nor
     * for one a shared tagging controller serves: it serves a service only on the routes the service's model gives
     * ({@code TagDispatcher#resolveHandler}), so the values its own path takes name no route of the service's.
     */
    /**
     * The method a request is matched on: the one of the resource method the router dispatched it to, which is GET for
     * a HEAD a GET method serves, as RESTEasy serves a HEAD no {@code @HEAD} method takes, so the HEAD is checked as
     * the operation that runs; the request's own otherwise, as for a context no router dispatched.
     */
    static String routedMethod(ContainerRequestContext ctx) {
        String method = ctx.getMethod().toUpperCase(Locale.ROOT);
        if (!HttpMethod.HEAD.equals(method)) {
            return method;
        }
        ResteasyReactiveRequestContext request = ResteasyRequests.of(ctx);
        return request != null && request.getTarget() != null
                && HttpMethod.GET.equals(request.getTarget().getHttpMethod()) ? HttpMethod.GET : method;
    }

    private static List<String> routedLabels(ContainerRequestContext ctx) {
        ResteasyReactiveRequestContext request = ResteasyRequests.of(ctx);
        if (request != null && request.getTarget() != null
                && AbstractTagsController.class.isAssignableFrom(request.getTarget().getResourceClass())) {
            return List.of();
        }
        UriInfo uriInfo = ctx.getUriInfo();
        MultivaluedMap<String, String> parameters = uriInfo == null ? null : uriInfo.getPathParameters();
        List<String> values = new ArrayList<>();
        if (parameters != null) {
            parameters.values().forEach(values::addAll);
        }
        return values;
    }

    /** The path without its trailing slashes, the root's own kept. */
    static String withoutTrailingSlash(String path) {
        String trimmed = path;
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Returns the Query action from GET query parameters or the POST form body, preserving the
     * entity stream. Both use the controller's Action-first, Operation-second rule; a POST URL
     * Action must not override the form operation that will execute.
     */
    public String queryAction(ContainerRequestContext ctx) {
        if ("GET".equalsIgnoreCase(ctx.getMethod())) {
            return AwsQueryServiceResolver.action(ctx.getUriInfo().getQueryParameters());
        }
        return AwsQueryServiceResolver.action(
                RequestBodyReader.formField(ctx, "Action"),
                RequestBodyReader.formField(ctx, "Operation"));
    }

    /** Returns the API version from the same Query input that the controller dispatches. */
    public String queryVersion(ContainerRequestContext ctx) {
        if ("GET".equalsIgnoreCase(ctx.getMethod())) {
            return ctx.getUriInfo().getQueryParameters().getFirst("Version");
        }
        return RequestBodyReader.formField(ctx, "Version");
    }

    /** The root form POST or CloudWatch GET that the Query controller dispatches. */
    public static boolean isQueryRequest(ContainerRequestContext ctx) {
        if ("GET".equalsIgnoreCase(ctx.getMethod())) {
            return ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY) instanceof ProtocolClaim claim
                    && claim.protocol() == WireProtocol.AWS_QUERY;
        }
        if (ctx.getUriInfo() == null) {
            return false;
        }
        String path = ctx.getUriInfo().getPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            return false;
        }
        return "POST".equalsIgnoreCase(ctx.getMethod()) && RequestBodyReader.isForm(ctx);
    }

    private record SubResourceAction(String queryParameter, String action) {}

    private static SubResourceAction sub(String queryParameter, String action) {
        return new SubResourceAction(queryParameter, action);
    }

    private static final List<SubResourceAction> GET_BUCKET_SUBRESOURCES = List.of(
            sub("uploads",           "s3:ListBucketMultipartUploads"),
            sub("notification",      "s3:GetBucketNotification"),
            sub("versioning",        "s3:GetBucketVersioning"),
            sub("versions",          "s3:ListBucketVersions"),
            sub("location",          "s3:GetBucketLocation"),
            sub("tagging",           "s3:GetBucketTagging"),
            sub("object-lock",       "s3:GetBucketObjectLockConfiguration"),
            sub("website",           "s3:GetBucketWebsite"),
            sub("logging",           "s3:GetBucketLogging"),
            sub("policyStatus",      "s3:GetBucketPolicyStatus"),
            sub("policy",            "s3:GetBucketPolicy"),
            sub("cors",              "s3:GetBucketCORS"),
            sub("lifecycle",         "s3:GetLifecycleConfiguration"),
            sub("acl",               "s3:GetBucketAcl"),
            sub("encryption",        "s3:GetEncryptionConfiguration"),
            sub("publicAccessBlock", "s3:GetBucketPublicAccessBlock"),
            sub("ownershipControls", "s3:GetBucketOwnershipControls"),
            sub("requestPayment",    "s3:GetBucketRequestPayment"),
            sub("accelerate",        "s3:GetAccelerateConfiguration"),
            sub("replication",       "s3:GetReplicationConfiguration"),
            sub("metrics",           "s3:GetMetricsConfiguration"),
            sub("intelligent-tiering", "s3:GetIntelligentTieringConfiguration"),
            sub("analytics",         "s3:GetAnalyticsConfiguration"),
            sub("inventory",         "s3:GetInventoryConfiguration"));

    private static final List<SubResourceAction> PUT_BUCKET_SUBRESOURCES = List.of(
            sub("notification",      "s3:PutBucketNotification"),
            sub("versioning",        "s3:PutBucketVersioning"),
            sub("tagging",           "s3:PutBucketTagging"),
            sub("object-lock",       "s3:PutBucketObjectLockConfiguration"),
            sub("website",           "s3:PutBucketWebsite"),
            sub("logging",           "s3:PutBucketLogging"),
            sub("policy",            "s3:PutBucketPolicy"),
            sub("cors",              "s3:PutBucketCORS"),
            sub("lifecycle",         "s3:PutLifecycleConfiguration"),
            sub("acl",               "s3:PutBucketAcl"),
            sub("encryption",        "s3:PutEncryptionConfiguration"),
            sub("publicAccessBlock", "s3:PutBucketPublicAccessBlock"),
            sub("ownershipControls", "s3:PutBucketOwnershipControls"),
            sub("requestPayment",    "s3:PutBucketRequestPayment"),
            sub("accelerate",        "s3:PutAccelerateConfiguration"),
            sub("replication",       "s3:PutReplicationConfiguration"),
            sub("metrics",           "s3:PutMetricsConfiguration"),
            sub("intelligent-tiering", "s3:PutIntelligentTieringConfiguration"),
            sub("analytics",         "s3:PutAnalyticsConfiguration"),
            sub("inventory",         "s3:PutInventoryConfiguration"));

    // AWS gives only DeleteBucketPolicy and DeleteBucketWebsite their own action; removing any other
    // sub-resource is authorised by the same Put* action that sets it. ?accelerate is absent because
    // S3Controller rejects DELETE on it with 405, so no mapping should claim the request.
    private static final List<SubResourceAction> DELETE_BUCKET_SUBRESOURCES = List.of(
            sub("tagging",           "s3:PutBucketTagging"),
            sub("website",           "s3:DeleteBucketWebsite"),
            sub("policy",            "s3:DeleteBucketPolicy"),
            sub("cors",              "s3:PutBucketCORS"),
            sub("lifecycle",         "s3:PutLifecycleConfiguration"),
            sub("encryption",        "s3:PutEncryptionConfiguration"),
            sub("publicAccessBlock", "s3:PutBucketPublicAccessBlock"),
            sub("ownershipControls", "s3:PutBucketOwnershipControls"),
            sub("replication",       "s3:PutReplicationConfiguration"),
            sub("metrics",           "s3:PutMetricsConfiguration"),
            sub("intelligent-tiering", "s3:PutIntelligentTieringConfiguration"),
            sub("analytics",         "s3:PutAnalyticsConfiguration"),
            sub("inventory",         "s3:PutInventoryConfiguration"));

    private static String resolveS3SubResourceAction(String method, ContainerRequestContext ctx) {
        MultivaluedMap<String, String> params = ctx.getUriInfo().getQueryParameters();
        // /{bucket}?acl -> bucket-level; /{bucket}/{key}?acl -> object-level.
        // A trailing slash is a valid key character, so /bucket/folder/?acl is an object request -
        // we cannot use endsWith("/") to infer bucket-level.
        String path = routedPath(ctx);
        String stripped = path.startsWith("/") ? path.substring(1) : path;
        int firstSlash = stripped.indexOf('/');
        boolean isBucketLevel = firstSlash < 0 || firstSlash == stripped.length() - 1;
        if (!isBucketLevel) {
            return objectSubResourceAction(method, params);
        }
        List<SubResourceAction> chain = switch (method) {
            case "GET" -> GET_BUCKET_SUBRESOURCES;
            case "PUT" -> PUT_BUCKET_SUBRESOURCES;
            case "DELETE" -> DELETE_BUCKET_SUBRESOURCES;
            default -> List.of();
        };
        for (SubResourceAction entry : chain) {
            if (params.containsKey(entry.queryParameter())) {
                return entry.action();
            }
        }
        return null;
    }

    /**
     * The operation an object sub-resource selects, checked in the order S3Controller dispatches
     * them: a request naming several runs the first, so it is checked as that one. A
     * {@code versionId} selects the version action AWS checks in place of an action that has one
     * (see {@link S3ObjectActions#forVersion}). Null where the controller falls through to the plain
     * object operation on the current version, which the rules check.
     */
    private static String objectSubResourceAction(String method, MultivaluedMap<String, String> params) {
        String versionId = params.getFirst("versionId");
        return switch (method) {
            case "GET" -> {
                if (params.containsKey("uploadId")) {
                    yield "s3:ListMultipartUploadParts";
                }
                if (params.containsKey("tagging")) {
                    yield S3ObjectActions.forVersion("s3:GetObjectTagging", versionId);
                }
                if (params.containsKey("annotation")) {
                    yield S3ObjectActions.forVersion(annotationReadAction(params), versionId);
                }
                if (params.containsKey("retention")) {
                    yield "s3:GetObjectRetention";
                }
                if (params.containsKey("legal-hold")) {
                    yield "s3:GetObjectLegalHold";
                }
                if (params.containsKey("acl")) {
                    yield S3ObjectActions.forVersion("s3:GetObjectAcl", versionId);
                }
                yield versionId != null ? "s3:GetObjectVersion" : null;
            }
            case "HEAD" -> {
                if (params.containsKey("annotation")) {
                    yield S3ObjectActions.forVersion(annotationReadAction(params), versionId);
                }
                yield versionId != null ? "s3:GetObjectVersion" : null;
            }
            case "PUT" -> {
                if (params.containsKey("tagging")) {
                    yield S3ObjectActions.forVersion("s3:PutObjectTagging", versionId);
                }
                if (params.containsKey("retention")) {
                    yield "s3:PutObjectRetention";
                }
                if (params.containsKey("legal-hold")) {
                    yield "s3:PutObjectLegalHold";
                }
                if (params.containsKey("acl")) {
                    yield S3ObjectActions.forVersion("s3:PutObjectAcl", versionId);
                }
                // A PUT naming an uploadId and a partNumber is UploadPart, which the rules check as
                // s3:PutObject, as they do PutObject and CopyObject.
                yield params.containsKey("annotation")
                        ? S3ObjectActions.forVersion("s3:PutObjectAnnotation", versionId)
                        : null;
            }
            case "DELETE" -> {
                if (params.containsKey("tagging")) {
                    yield S3ObjectActions.forVersion("s3:DeleteObjectTagging", versionId);
                }
                if (params.containsKey("annotation")) {
                    yield S3ObjectActions.forVersion("s3:DeleteObjectAnnotation", versionId);
                }
                if (params.containsKey("uploadId")) {
                    yield "s3:AbortMultipartUpload";
                }
                yield versionId != null ? "s3:DeleteObjectVersion" : null;
            }
            case "POST" -> {
                if (params.containsKey("uploads")) {
                    yield "s3:PutObject";
                }
                if (params.containsKey("restore")) {
                    yield "s3:RestoreObject";
                }
                if (params.containsKey("select")) {
                    // SelectObjectContent reads the current object; its modeled input names no version.
                    yield "s3:GetObject";
                }
                yield params.containsKey("uploadId") ? "s3:PutObject" : null;
            }
            default -> null;
        };
    }

    /** A named annotation is GetObjectAnnotation; an empty or absent name lists them, as S3Controller does. */
    private static String annotationReadAction(MultivaluedMap<String, String> params) {
        String name = params.getFirst("annotationName");
        return name != null && !name.isEmpty() ? "s3:GetObjectAnnotation" : "s3:ListObjectAnnotations";
    }

}
