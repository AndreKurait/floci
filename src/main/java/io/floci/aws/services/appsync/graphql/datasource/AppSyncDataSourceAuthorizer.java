package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.appsync.AppSyncResourceType;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.rds.RdsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Checks the data source role before a resolver accesses a backing AWS resource. */
@ApplicationScoped
public class AppSyncDataSourceAuthorizer {

    private static final String SESSION_NAME = "APPSYNC_ASSUME_ROLE";
    private static final String LAMBDA_REFUSAL = "Lambda:IllegalArgument";
    private static final String DYNAMODB_REFUSAL = "DynamoDB:DynamoDbException";
    private static final String LAMBDA_EXCEPTION = "software.amazon.awssdk.services.lambda.model.LambdaException: ";

    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trustEvaluator;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ForwardedRequestAuthorizer forwarded;
    private final RdsService rdsService;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;

    @Inject
    public AppSyncDataSourceAuthorizer(IamService iamService,
                                       AssumeRolePolicyEvaluator trustEvaluator,
                                       RoleResourceAccessAuthorizer roleAccess,
                                       ForwardedRequestAuthorizer forwarded,
                                       RdsService rdsService,
                                       RegionResolver regionResolver,
                                       EmulatorConfig config) {
        this.iamService = iamService;
        this.trustEvaluator = trustEvaluator;
        this.roleAccess = roleAccess;
        this.forwarded = forwarded;
        this.rdsService = rdsService;
        this.regionResolver = regionResolver;
        this.config = config;
    }

    /**
     * Checks {@code dataSource}'s role before a resolver reaches the resource behind it: that the role is one AppSync
     * may take on for the data source, and that it may act on the resource a Lambda or relational database data source
     * names. A DynamoDB data source's role is decided on each request its invoker sends
     * ({@link #authorizeRequest}).
     */
    public void authorize(DataSource dataSource, String region) {
        // HTTP authorization depends on its optional signing configuration and is handled by its invoker.
        if (dataSource.getType() == DataSourceType.NONE || dataSource.getType() == DataSourceType.HTTP
                || !config.services().iam().enforcementEnabled()) {
            return;
        }
        assumableRole(dataSource);
        List<Permission> permissions = permissions(dataSource, region);
        if (permissions.isEmpty()) {
            // Let the invoker report a malformed/unsupported operation or missing configuration.
            return;
        }
        String roleArn = dataSource.getServiceRoleArn();
        for (Permission permission : permissions) {
            Optional<String> refusal = roleAccess.failClosedResourceRefusal(roleArn, permission.action(),
                    permission.resource(), region, Map.of());
            if (refusal.isPresent()) {
                throw refused(dataSource, permission, refusal.get(), roleArn);
            }
        }
    }

    /**
     * Refuses the request for {@code operation}, as {@code <namespace>:<Operation>}, that a resolver has DynamoDB
     * make as the data source's role, unless the role may make it as the same request made directly may be made
     * ({@link RoleResourceAccessAuthorizer#requestRefusal}): the action, its resources and their keys come from the
     * generated tables, a query of an index on the index, and the role also needs what the request has DynamoDB ask of
     * another service as the caller, a table's customer managed key among them. Nothing is checked with IAM
     * enforcement off.
     */
    public void authorizeRequest(DataSource dataSource, String operation, JsonNode request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        AwsArnUtils.Arn role = assumableRole(dataSource);
        String roleArn = dataSource.getServiceRoleArn();
        Optional<String> refusal = roleAccess.requestRefusal(roleArn, operation, SentRequest.json(request),
                role.partition(), region, role.accountId());
        if (refusal.isPresent()) {
            throw new AwsException(DYNAMODB_REFUSAL, asAppSyncSession(refusal.get(), roleArn), 403);
        }
    }

    /**
     * Whether DynamoDB is called with the credentials of the operation's caller, not the role's
     * ({@code dynamodbConfig.useCallerCredentials}).
     */
    static boolean usesCallerCredentials(DataSource dataSource) {
        return Boolean.parseBoolean(text(dataSource.getDynamodbConfig(), "useCallerCredentials"));
    }

    /**
     * As {@link #authorizeRequest}, for a data source that uses the credentials of {@code caller}: the caller's
     * policies decide the request, not the role's, and DynamoDB's refusal names the caller. AWS answers a caller
     * without {@code dynamodb:GetItem} so whatever the role may do, and one with it reads through a role denied every
     * DynamoDB action
     * (https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/appsync__cognito-identity__dynamodb/check_deep_appsync_2_appsync_authz_caller_credentials_getitem_denied_item_unchanged.py).
     * The data source still needs a role AppSync may take on. An operation whose caller gave no IAM credential has
     * none to use, and is refused.
     */
    public void authorizeCallersRequest(DataSource dataSource, OperationCaller caller, String operation,
                                        JsonNode request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        AwsArnUtils.Arn role = assumableRole(dataSource);
        if (caller.isNobody()) {
            throw denied(dataSource, "it uses the caller's credentials, and the caller gave no IAM credentials");
        }
        caller.call(as -> forwarded.madeForRefusal(as, null, operation, SentRequest.json(request), role.partition(),
                region, role.accountId())).ifPresent(refusal -> {
                    throw new AwsException(DYNAMODB_REFUSAL, refusal, 403);
                });
    }

    /**
     * The ARN of {@code dataSource}'s role. Refuses a data source with no role, one not of an IAM role, of another
     * account or partition, one IAM does not hold, or one that does not trust AppSync for the data source's API.
     */
    private AwsArnUtils.Arn assumableRole(DataSource dataSource) {
        String roleArn = dataSource.getServiceRoleArn();
        if (roleArn == null || roleArn.isBlank()) {
            throw denied(dataSource, "no serviceRoleArn is configured");
        }
        AwsArnUtils.Arn roleId;
        try {
            roleId = AwsArnUtils.parse(roleArn);
        } catch (IllegalArgumentException e) {
            throw denied(dataSource, "serviceRoleArn is not an IAM role ARN");
        }
        if (!AwsArnShapes.isIamRole(roleId)
                || roleId.resource().endsWith("/")) {
            throw denied(dataSource, "serviceRoleArn is not an IAM role ARN");
        }
        AwsArnUtils.Arn sourceId;
        try {
            sourceId = AwsArnUtils.parse(dataSource.getDataSourceArn());
        } catch (IllegalArgumentException e) {
            throw denied(dataSource, "data source ARN is invalid");
        }
        if (!"appsync".equals(sourceId.service()) || !sourceId.partition().equals(roleId.partition())
                || !sourceId.accountId().equals(roleId.accountId())) {
            throw denied(dataSource, "service role belongs to a different account or partition");
        }
        int suffix = sourceId.resource().indexOf(AppSyncResourceType.DATA_SOURCE.segment());
        if (!sourceId.resource().startsWith(AppSyncResourceType.API.segment()) || suffix < 0) {
            throw denied(dataSource, "data source ARN is invalid");
        }
        String sourceArn = dataSource.getDataSourceArn().substring(0,
                dataSource.getDataSourceArn().indexOf(AppSyncResourceType.DATA_SOURCE.segment()));
        String sourceAccount = sourceId.accountId();
        String roleName = roleId.resource().substring(roleId.resource().lastIndexOf('/') + 1);
        Optional<IamRole> role = iamService.findRole(roleId.accountId(), roleName);
        if (role.isEmpty()) {
            throw denied(dataSource, "service role does not exist");
        }
        if (!roleArn.equals(role.get().getArn())) {
            throw denied(dataSource, "service role does not exist");
        }
        String servicePrincipal = ServicePrincipals.of("appsync");
        if (!trustEvaluator.allowsService(role.get(), servicePrincipal, sourceArn, sourceAccount)) {
            throw denied(dataSource, "service role does not trust " + servicePrincipal);
        }
        return roleId;
    }

    private static String asAppSyncSession(String refusal, String roleArn) {
        return AccessDeniedMessages.withCaller(refusal,
                RoleResourceAccessAuthorizer.sessionArn(roleArn) + "/" + SESSION_NAME);
    }

    /**
     * The error for a role the backing service refuses. AppSync does not answer for the service: it relays the
     * service's own refusal, naming the role's {@code APPSYNC_ASSUME_ROLE} session, under that service's error
     * type, {@code Lambda:IllegalArgument} for a function and, from {@link #authorizeRequest},
     * {@code DynamoDB:DynamoDbException} for a table.
     * Lambda's refusal is recorded whole, as the AWS SDK for Java 2.x's exception for the call that failed.
     * DynamoDB's is recorded by the action it names, so its text is the refusal alone. A data source of another
     * type, whose refusal is not recorded, keeps {@code AccessDeniedException}.
     */
    private static AwsException refused(DataSource dataSource, Permission permission, String refusal,
                                        String roleArn) {
        if (dataSource.getType() == DataSourceType.AWS_LAMBDA) {
            return new AwsException(LAMBDA_REFUSAL, AwsErrorMessages.relayed(
                    LAMBDA_EXCEPTION + asAppSyncSession(refusal, roleArn), "Lambda", 403), 403);
        }
        return denied(dataSource, "service role cannot perform " + permission.action()
                + " on " + permission.resource());
    }

    private List<Permission> permissions(DataSource dataSource, String region) {
        return switch (dataSource.getType()) {
            case AMAZON_DYNAMODB -> List.of();
            case AWS_LAMBDA -> lambdaPermissions(dataSource);
            case RELATIONAL_DATABASE -> relationalPermissions(dataSource, region);
            default -> throw denied(dataSource, "data source type is not supported for role authorization");
        };
    }

    private List<Permission> lambdaPermissions(DataSource dataSource) {
        String functionArn = text(dataSource.getLambdaConfig(), "lambdaFunctionArn");
        return functionArn == null ? List.of()
                : List.of(new Permission(IamAuthorizedActions.actionFor("lambda", "Invoke"), functionArn));
    }

    /** The secret is decided where the Data API reads it as the role ({@code SecretKeyAuthorizer.getSecretValue}). */
    private List<Permission> relationalPermissions(DataSource dataSource, String region) {
        Map<String, Object> config = dataSource.getRelationalDatabaseConfig();
        Object rawEndpoint = config == null ? null : config.get("rdsHttpEndpointConfig");
        if (!(rawEndpoint instanceof Map<?, ?> endpoint)) {
            return List.of();
        }
        String cluster = text(endpoint, "dbClusterIdentifier");
        String secret = text(endpoint, "awsSecretStoreArn");
        if (cluster == null || secret == null) {
            return List.of();
        }
        String endpointRegion = text(endpoint, "awsRegion");
        String clusterArn = RelationalClusterArn.of(rdsService, cluster,
                endpointRegion == null ? region : endpointRegion, regionResolver.getAccountId());
        return List.of(new Permission(IamAuthorizedActions.actionFor("rds-data", "ExecuteStatement"), clusterArn));
    }

    private static String text(Map<?, ?> values, String key) {
        Object value = values == null ? null : values.get(key);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value);
    }

    private static AwsException denied(DataSource dataSource, String reason) {
        return new AwsException("AccessDeniedException",
                "AppSync data source " + dataSource.getName() + ": " + reason, 403);
    }

    private record Permission(String action, String resource) {}
}
