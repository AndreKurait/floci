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
    private final RoleResourceAccessAuthorizer access;
    private final RdsService rdsService;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;

    @Inject
    public AppSyncDataSourceAuthorizer(IamService iamService,
                                       AssumeRolePolicyEvaluator trustEvaluator,
                                       RoleResourceAccessAuthorizer access,
                                       RdsService rdsService,
                                       RegionResolver regionResolver,
                                       EmulatorConfig config) {
        this.iamService = iamService;
        this.trustEvaluator = trustEvaluator;
        this.access = access;
        this.rdsService = rdsService;
        this.regionResolver = regionResolver;
        this.config = config;
    }

    public void authorize(DataSource dataSource, String region) {
        // HTTP authorization depends on its optional signing configuration and is handled by its invoker.
        if (dataSource.getType() == DataSourceType.NONE || dataSource.getType() == DataSourceType.HTTP
                || !config.services().iam().enforcementEnabled()) {
            return;
        }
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
        if (dataSource.getType() == DataSourceType.AMAZON_DYNAMODB) {
            // Its permission is checked on the request DynamoDB gets, once the invoker has made it.
            return;
        }

        List<Permission> permissions = permissions(dataSource, region);
        if (permissions.isEmpty()) {
            // Let the invoker report a malformed/unsupported operation or missing configuration.
            return;
        }
        for (Permission permission : permissions) {
            Optional<String> refusal = access.failClosedResourceRefusal(roleArn, permission.action(),
                    permission.resource(), region, Map.of());
            if (refusal.isPresent()) {
                throw refused(dataSource, permission, refusal.get(), roleArn);
            }
        }
    }

    /**
     * Checks that the data source's role, which {@link #authorize} has accepted, may make {@code request}, the one
     * DynamoDB gets for {@code operation}: on the table or index it names and with the condition keys it carries, as
     * the same request signed by the role is checked.
     */
    void authorizeDynamoDb(DataSource dataSource, String operation, JsonNode request, String region) {
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        String roleArn = dataSource.getServiceRoleArn();
        AwsArnUtils.Arn role = AwsArnUtils.parse(roleArn);
        Optional<String> refusal = access.requestRefusal(roleArn, "dynamodb:" + operation, SentRequest.json(request),
                role.partition(), region, role.accountId());
        if (refusal.isPresent()) {
            throw new AwsException(DYNAMODB_REFUSAL, asAppSyncSession(refusal.get(), roleArn), 403);
        }
    }

    private static String asAppSyncSession(String refusal, String roleArn) {
        return AccessDeniedMessages.withCaller(refusal,
                RoleResourceAccessAuthorizer.sessionArn(roleArn) + "/" + SESSION_NAME);
    }

    /**
     * The error for a role the backing service refuses. AppSync does not answer for the service: it relays the
     * service's own refusal, naming the role's {@code APPSYNC_ASSUME_ROLE} session, under that service's error
     * type, {@code Lambda:IllegalArgument} for a function and, from {@link #authorizeDynamoDb},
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
            case AWS_LAMBDA -> lambdaPermissions(dataSource);
            case RELATIONAL_DATABASE -> relationalPermissions(dataSource, region);
            default -> throw denied(dataSource, "data source type is not supported for role authorization");
        };
    }

    private List<Permission> lambdaPermissions(DataSource dataSource) {
        String functionArn = text(dataSource.getLambdaConfig(), "lambdaFunctionArn");
        return functionArn == null ? List.of() : List.of(new Permission("lambda:InvokeFunction", functionArn));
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
        return List.of(new Permission("rds-data:ExecuteStatement", clusterArn));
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
