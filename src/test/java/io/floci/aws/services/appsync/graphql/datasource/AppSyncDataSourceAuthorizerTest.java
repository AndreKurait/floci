package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AppSyncDataSourceAuthorizerTest {

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/appsync/Resolver";
    private static final String DATA_SOURCE_ARN =
            "arn:aws:appsync:us-east-1:000000000000:apis/example/datasources/Products";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/Products";
    private static final String DYNAMODB_REFUSAL = "DynamoDB:DynamoDbException";
    private static final String TRUST = """
            {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
              "Principal":{"Service":"appsync.amazonaws.com"}}}
            """;

    private final IamService iam = mock(IamService.class);
    private final RegionResolver regionResolver = mock(RegionResolver.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
    private final EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
    private Map<String, String> tableTags = Map.of();
    private final StoredResourceArns dynamoDb = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "dynamodb";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Map<String, String> storedTags(String arn) {
            return TABLE_ARN.equals(arn) ? tableTags : Map.of();
        }
    };
    private final AppSyncDataSourceAuthorizer authorizer = AppSyncAuthorizers.authorizer(
            iam, regionResolver, mapper, config, dynamoDb);

    @BeforeEach
    void enableIamEnforcement() {
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
    }

    private record DynamoDbRequest(String operation, String index) {}

    private DataSource dataSource(DataSourceType type) {
        DataSource source = new DataSource();
        source.setName("Products");
        source.setType(type);
        source.setDataSourceArn(DATA_SOURCE_ARN);
        source.setServiceRoleArn(ROLE_ARN);
        source.setDynamodbConfig(Map.of("tableName", "Products"));
        source.setLambdaConfig(Map.of("lambdaFunctionArn",
                "arn:aws:lambda:us-east-1:000000000000:function:products"));
        source.setRelationalDatabaseConfig(Map.of("rdsHttpEndpointConfig", Map.of(
                "dbClusterIdentifier", "products", "awsSecretStoreArn",
                "arn:aws:secretsmanager:us-east-1:000000000000:secret:products")));
        return source;
    }

    private void role(String trust, String policy) {
        IamRole role = new IamRole("id", "Resolver", "/appsync/", ROLE_ARN, trust);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE_ARN))
                .thenReturn(CallerContext.of(List.of(policy)));
    }

    private static String allow(String action, String resource) {
        return """
                {"Statement":{"Effect":"Allow","Action":"%s","Resource":"%s"}}
                """.formatted(action, resource);
    }

    private static AwsException denied(AppSyncDataSourceAuthorizer authorizer, DataSource source,
                                       Object request) {
        AwsException error = assertThrows(AwsException.class,
                () -> authorizer.authorize(source, request, "us-east-1"));
        assertEquals("AccessDeniedException", error.getErrorCode());
        return error;
    }

    /** A role the backing service refuses: the field fails under the service's own error type. */
    private static AwsException refused(AppSyncDataSourceAuthorizer authorizer, DataSource source,
                                        Object request, String errorType) {
        AwsException error = assertThrows(AwsException.class,
                () -> authorizer.authorize(source, request, "us-east-1"));
        assertEquals(errorType, error.getErrorCode());
        return error;
    }

    @Test
    void noneNeedsNoRoleOrIamCall() {
        DataSource source = dataSource(DataSourceType.NONE);
        source.setServiceRoleArn(null);
        authorizer.authorize(source, Map.of(), "us-east-1");
        verifyNoInteractions(iam);
    }

    @Test
    void disabledEnforcementPreservesUnmanagedDataSources() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);
        for (DataSourceType type : List.of(DataSourceType.AMAZON_DYNAMODB,
                DataSourceType.AWS_LAMBDA, DataSourceType.RELATIONAL_DATABASE)) {
            DataSource source = dataSource(type);
            source.setServiceRoleArn(null);
            authorizer.authorize(source, Map.of(), "us-east-1");
        }
        verifyNoInteractions(iam);
    }

    @Test
    void missingRoleAndCrossAccountRoleDenyBeforeDispatch() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        source.setServiceRoleArn(null);
        denied(authorizer, source, Map.of("operation", "GetItem"));
        source.setServiceRoleArn("arn:aws:iam::111111111111:role/Resolver");
        denied(authorizer, source, Map.of("operation", "GetItem"));
        verifyNoInteractions(iam);
    }

    @Test
    void untrustedRoleDenialNamesTheOnePrincipalOfEveryPartition() {
        String chinaRoleArn = "arn:aws-cn:iam::000000000000:role/appsync/Resolver";
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        source.setDataSourceArn("arn:aws-cn:appsync:cn-north-1:000000000000:apis/example/datasources/Products");
        source.setServiceRoleArn(chinaRoleArn);
        IamRole role = new IamRole("id", "Resolver", "/appsync/", chinaRoleArn, """
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"lambda.amazonaws.com"}}}
                """);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.of(role));
        AwsException error = assertThrows(AwsException.class,
                () -> authorizer.authorize(source, Map.of("operation", "Invoke"), "cn-north-1"));
        assertEquals("AccessDeniedException", error.getErrorCode());
        assertEquals("AppSync data source Products: service role does not trust appsync.amazonaws.com",
                error.getMessage());
    }

    @Test
    void untrustedRoleDenies() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"lambda.amazonaws.com"}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source, Map.of("operation", "Invoke"));
    }

    @Test
    void unknownRoleDeniesWhenEnforcementIsEnabled() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.empty());

        denied(authorizer, source, Map.of("operation", "Invoke"));

        verify(iam).findRole("000000000000", "Resolver");
        verify(iam, never()).resolvePrincipalContext(ROLE_ARN);
    }

    @Test
    void aDenyOnTheTablesTagsStopsTheResolver() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, """
                {"Statement":[{"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"%s"},
                  {"Effect":"Deny","Action":"dynamodb:GetItem","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}
                """.formatted(TABLE_ARN));
        tableTags = Map.of("team", "blue");
        refused(authorizer, source, Map.of("operation", "GetItem"), DYNAMODB_REFUSAL);
        tableTags = Map.of("team", "red");
        authorizer.authorize(source, Map.of("operation", "GetItem"), "us-east-1");
    }

    @Test
    void partialWildcardServicePrincipalCannotTrustAppSync() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.*"}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source, Map.of("operation", "Invoke"));
    }

    @Test
    void sourceConditionsRestrictWhichApiCanUseTheRole() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        String policy = allow("lambda:InvokeFunction", "*");
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"},
                  "Condition":{"StringEquals":{"aws:SourceAccount":"000000000000"},
                               "ArnEquals":{"aws:SourceArn":"arn:aws:appsync:us-east-1:000000000000:apis/example"}}}}
                """, policy);
        authorizer.authorize(source, Map.of("operation", "Invoke"), "us-east-1");
        source.setDataSourceArn(
                "arn:aws:appsync:us-east-1:000000000000:apis/another/datasources/Products");
        denied(authorizer, source, Map.of("operation", "Invoke"));
    }

    @Test
    void unsupportedTrustConditionFailsClosed() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"},
                  "Condition":{"StringEquals":{"aws:PrincipalTag/team":"admin"}}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source, Map.of("operation", "Invoke"));
    }

    @Test
    void sourceArnConditionsAreCaseSensitive() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"},
                  "Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:appsync:us-east-1:000000000000:apis/EXAMPLE"}}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source, Map.of("operation", "Invoke"));
    }

    @Test
    void missingTrustEffectDoesNotGrantAccess() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source, Map.of("operation", "Invoke"));
    }

    @Test
    void requestedRegionConditionUsesInvocationRegion() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role(TRUST, """
                {"Statement":{"Effect":"Allow","Action":"lambda:InvokeFunction",
                  "Resource":"*","Condition":{"StringEquals":{"aws:RequestedRegion":"us-east-1"}}}}
                """);
        authorizer.authorize(source, Map.of("operation", "Invoke"), "us-east-1");
        assertThrows(AwsException.class,
                () -> authorizer.authorize(source, Map.of("operation", "Invoke"), "eu-west-1"));
    }

    @Test
    void unsupportedOperationCannotSkipPolicyEvaluation() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, allow("dynamodb:GetItem", "*"));
        denied(authorizer, source, Map.of("operation", "BatchGetItem"));
    }

    @Test
    void conditionalDenyOnlyAppliesToItsSourceAccount() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":[
                  {"Effect":"Allow","Action":"sts:AssumeRole",
                   "Principal":{"Service":"appsync.amazonaws.com"}},
                  {"Effect":"Deny","Action":"sts:AssumeRole",
                   "Principal":{"Service":"appsync.amazonaws.com"},
                   "Condition":{"StringEquals":{"aws:SourceAccount":"111111111111"}}}
                ]}
                """, allow("lambda:InvokeFunction", "*"));
        authorizer.authorize(source, Map.of("operation", "Invoke"), "us-east-1");
    }

    @Test
    void missingDataSourceArnCannotBypassSourceConditions() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        source.setDataSourceArn(null);
        role(TRUST, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source, Map.of("operation", "Invoke"));
    }

    @Test
    void lambdaNeedsInvokeOnTheConfiguredFunction() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role(TRUST, allow("lambda:InvokeFunction",
                "arn:aws:lambda:us-east-1:000000000000:function:products"));
        authorizer.authorize(source, Map.of("operation", "Invoke"), "us-east-1");
        role(TRUST, allow("lambda:InvokeFunction",
                "arn:aws:lambda:us-east-1:000000000000:function:other"));
        refused(authorizer, source, Map.of("operation", "Invoke"), "Lambda:IllegalArgument");
    }

    // Catches: a role without lambda:InvokeFunction failing with AccessDeniedException, where AppSync
    // answers with Lambda's own refusal: errorType Lambda:IllegalArgument, the AWS SDK for Java 2.x's
    // LambdaException text naming the role's APPSYNC_ASSUME_ROLE session, the missing action and the policy
    // kind that refused; and a session ARN fixed to the commercial partition for a role of another one.
    @ParameterizedTest
    @CsvSource({"aws,us-east-1", "aws-cn,cn-north-1"})
    void lambdaRefusalIsLambdasOwnAndNamesTheAppSyncSession(String partition, String region) {
        String roleArn = "arn:" + partition + ":iam::000000000000:role/appsync/Resolver";
        String functionArn = "arn:" + partition + ":lambda:" + region + ":000000000000:function:products";
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        source.setDataSourceArn("arn:" + partition + ":appsync:" + region
                + ":000000000000:apis/example/datasources/Products");
        source.setServiceRoleArn(roleArn);
        source.setLambdaConfig(Map.of("lambdaFunctionArn", functionArn));
        IamRole role = new IamRole("id", "Resolver", "/appsync/", roleArn, TRUST);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(roleArn)).thenReturn(CallerContext.of(List.of(
                allow("logs:PutLogEvents", "*"))));

        AwsException error = assertThrows(AwsException.class,
                () -> authorizer.authorize(source, Map.of("operation", "Invoke"), region));

        assertEquals("Lambda:IllegalArgument", error.getErrorCode());
        assertEquals(403, error.getHttpStatus());
        assertTrue(error.getMessage().matches(
                "\\Qsoftware.amazon.awssdk.services.lambda.model.LambdaException: User: arn:" + partition
                        + ":sts::000000000000:assumed-role/Resolver/APPSYNC_ASSUME_ROLE is not authorized to "
                        + "perform: lambda:InvokeFunction on resource: " + functionArn + " because no "
                        + "identity-based policy allows the lambda:InvokeFunction action (Service: Lambda, "
                        + "Status Code: 403, Request ID: \\E[0-9a-f-]{36}\\Q) (SDK Attempt Count: 1)\\E"),
                error.getMessage());
    }

    // Catches: a refusal that blames the identity-based policy when the role's permissions boundary is
    // what does not allow the action.
    @Test
    void refusalNamesThePermissionsBoundaryThatDoesNotAllowTheAction() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        String boundary = allow("logs:PutLogEvents", "*");
        IamRole role = new IamRole("id", "Resolver", "/appsync/", ROLE_ARN, TRUST);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of(
                allow("lambda:InvokeFunction", "*"))).withBoundaryPolicy(boundary));

        AwsException error = refused(authorizer, source, Map.of("operation", "Invoke"), "Lambda:IllegalArgument");

        assertTrue(error.getMessage().contains(
                " because no permissions boundary allows the lambda:InvokeFunction action"), error.getMessage());
    }

    // Catches: a write the role does not allow failing with AccessDeniedException, where AppSync answers
    // with DynamoDB:DynamoDbException naming dynamodb:PutItem and nothing is written.
    @Test
    void dynamoDbRefusalIsDynamoDbsOwnAndNamesTheAction() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, allow("dynamodb:GetItem", TABLE_ARN));

        AwsException error = refused(authorizer, source, Map.of("operation", "PutItem"), DYNAMODB_REFUSAL);

        assertTrue(error.getMessage().startsWith(
                "User: arn:aws:sts::000000000000:assumed-role/Resolver/APPSYNC_ASSUME_ROLE "
                        + "is not authorized to perform: dynamodb:PutItem on resource: " + TABLE_ARN
                        + " because no identity-based policy allows the dynamodb:PutItem action"),
                error.getMessage());
    }

    @Test
    void dynamoDbIndexQueryUsesIndexArnAndItsOwnAction() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, allow("dynamodb:Query",
                "arn:aws:dynamodb:us-east-1:000000000000:table/Products/index/byCategory"));
        authorizer.authorize(source, Map.of("operation", "Query", "index", "byCategory"), "us-east-1");
        refused(authorizer, source, Map.of("operation", "Scan", "index", "byCategory"), DYNAMODB_REFUSAL);
        refused(authorizer, source, Map.of("operation", "Query", "index", "other"), DYNAMODB_REFUSAL);
    }

    @Test
    void jsonNodeDynamoDbRequestsCannotBypassOperationAndIndexPermissions() throws Exception {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, allow("dynamodb:GetItem", "*"));
        refused(authorizer, source, mapper.readTree("""
                {"operation":"PutItem","key":{"id":{"S":"7"}}}
                """), DYNAMODB_REFUSAL);

        role(TRUST, allow("dynamodb:Query",
                "arn:aws:dynamodb:us-east-1:000000000000:table/Products"));
        refused(authorizer, source, mapper.readTree("""
                {"operation":"Query","index":"byCategory"}
                """), DYNAMODB_REFUSAL);
        role(TRUST, allow("dynamodb:Query",
                "arn:aws:dynamodb:us-east-1:000000000000:table/Products/index/byCategory"));
        authorizer.authorize(source, mapper.readTree("""
                {"operation":"Query","index":"byCategory"}
                """), "us-east-1");
    }

    @Test
    void serializableDynamoDbRequestsUseTheSameAuthorizationShapeAsTheInvoker() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, allow("dynamodb:GetItem", "*"));
        refused(authorizer, source, new DynamoDbRequest("PutItem", null), DYNAMODB_REFUSAL);
        role(TRUST, allow("dynamodb:Query",
                "arn:aws:dynamodb:us-east-1:000000000000:table/Products"));
        refused(authorizer, source, new DynamoDbRequest("Query", "byCategory"), DYNAMODB_REFUSAL);
    }

    /** The secret is decided where the Data API reads it as the role. */
    @Test
    void rdsRequiresTheClusterPermission() {
        DataSource source = dataSource(DataSourceType.RELATIONAL_DATABASE);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:products";
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:products";
        role(TRUST, allow("secretsmanager:GetSecretValue", secret));
        denied(authorizer, source, "select 1");
        role(TRUST, allow("rds-data:ExecuteStatement", cluster));
        authorizer.authorize(source, "select 1", "us-east-1");
    }

    @Test
    void rdsAuthorizationChecksTheActualTargetAccount() {
        DataSource source = dataSource(DataSourceType.RELATIONAL_DATABASE);
        when(regionResolver.getAccountId()).thenReturn("111111111111");
        role(TRUST, """
                {"Statement":[
                  {"Effect":"Allow","Action":"rds-data:ExecuteStatement",
                   "Resource":"arn:aws:rds:us-east-1:000000000000:cluster:products"},
                  {"Effect":"Allow","Action":"secretsmanager:GetSecretValue","Resource":"*"}
                ]}
                """);
        denied(authorizer, source, "select 1");
    }
}
