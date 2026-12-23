package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.appsync.AppSyncResourceType;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.dynamodb.DynamoDbResourceType;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.rds.RdsResourceType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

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
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final EmulatorConfig config;

    @Inject
    public AppSyncDataSourceAuthorizer(IamService iamService,
                                       AssumeRolePolicyEvaluator trustEvaluator,
                                       RoleResourceAccessAuthorizer access,
                                       RegionResolver regionResolver,
                                       ObjectMapper objectMapper,
                                       EmulatorConfig config) {
        this.iamService = iamService;
        this.trustEvaluator = trustEvaluator;
        this.access = access;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.config = config;
    }

    public void authorize(DataSource dataSource, Object request, String region) {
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

        List<Permission> permissions = permissions(dataSource, request, region, roleId);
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
     * The error for a role the backing service refuses. AppSync does not answer for the service: it relays the
     * service's own refusal, naming the role's {@code APPSYNC_ASSUME_ROLE} session, under that service's error
     * type, {@code Lambda:IllegalArgument} for a function and {@code DynamoDB:DynamoDbException} for a table.
     * Lambda's refusal is recorded whole, as the AWS SDK for Java 2.x's exception for the call that failed.
     * DynamoDB's is recorded by the action it names, so its text is the refusal alone. A data source of another
     * type, whose refusal is not recorded, keeps {@code AccessDeniedException}.
     */
    private static AwsException refused(DataSource dataSource, Permission permission, String refusal,
                                        String roleArn) {
        String text = AccessDeniedMessages.withCaller(refusal,
                RoleResourceAccessAuthorizer.sessionArn(roleArn) + "/" + SESSION_NAME);
        return switch (dataSource.getType()) {
            case AWS_LAMBDA -> new AwsException(LAMBDA_REFUSAL,
                    AwsErrorMessages.relayed(LAMBDA_EXCEPTION + text, "Lambda", 403), 403);
            case AMAZON_DYNAMODB -> new AwsException(DYNAMODB_REFUSAL, text, 403);
            default -> denied(dataSource, "service role cannot perform " + permission.action()
                    + " on " + permission.resource());
        };
    }

    private List<Permission> permissions(DataSource dataSource, Object request, String region,
                                         AwsArnUtils.Arn roleId) {
        return switch (dataSource.getType()) {
            case AMAZON_DYNAMODB -> dynamoDbPermissions(dataSource, request, region, roleId);
            case AWS_LAMBDA -> lambdaPermissions(dataSource);
            case RELATIONAL_DATABASE -> relationalPermissions(dataSource, region);
            default -> throw denied(dataSource, "data source type is not supported for role authorization");
        };
    }

    private List<Permission> dynamoDbPermissions(DataSource dataSource, Object request, String region,
                                                  AwsArnUtils.Arn roleId) {
        String table = text(dataSource.getDynamodbConfig(), "tableName");
        JsonNode normalized = objectMapper.valueToTree(request == null ? Map.of() : request);
        String operation = JsonNodes.asText(normalized.path("operation"), null);
        if (table == null || operation == null) {
            return List.of();
        }
        String action = switch (operation) {
            case "GetItem", "PutItem", "UpdateItem", "DeleteItem", "Query", "Scan" ->
                    "dynamodb:" + operation;
            default -> throw denied(dataSource, "DynamoDB operation is not supported for role authorization");
        };
        String resource = new AwsArnUtils.Arn(roleId.partition(), "dynamodb", region,
                roleId.accountId(), DynamoDbResourceType.TABLE.prefix() + table).toString();
        String index = JsonNodes.asText(normalized.path("index"), null);
        if (index != null && !index.isBlank()
                && ("dynamodb:Query".equals(action) || "dynamodb:Scan".equals(action))) {
            resource += DynamoDbResourceType.INDEX.nestedPrefix() + index;
        }
        return List.of(new Permission(action, resource));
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
        String clusterArn = AwsArnUtils.looksLikeArn(cluster) ? cluster
                : AwsArnUtils.Arn.of("rds", endpointRegion == null ? region : endpointRegion,
                        regionResolver.getAccountId(), RdsResourceType.DB_CLUSTER.prefix() + cluster).toString();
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
