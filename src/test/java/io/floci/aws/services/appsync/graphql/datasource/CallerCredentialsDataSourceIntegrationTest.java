package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.appsync.GraphqlSidecarClient;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlanResult;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlannedDirective;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlannedField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.ResolveSpec;
import io.floci.aws.services.appsync.graphql.AppSyncExecutionController;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuth;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuthContext;
import io.floci.aws.services.appsync.model.AuthenticationType;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.signer.Aws4Signer;
import software.amazon.awssdk.auth.signer.params.Aws4SignerParams;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.kms.KmsClient;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * A DynamoDB data source with {@code useCallerCredentials}, from the caller's signed GraphQL request through the
 * sidecar's callback to the table: who the caller is decides each read and write, not the data source's role. The
 * GraphQL sidecar is a stand-in that calls the resolver back over HTTP as the real one does.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class CallerCredentialsDataSourceIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String REFUSED = "DynamoDB:DynamoDbException";
    private static final String NOTHING_ON_DYNAMODB = """
            {"Effect":"Deny","Action":"dynamodb:*","Resource":"*"}""";
    private static final String ANYTHING_ON_DYNAMODB = """
            {"Effect":"Allow","Action":"dynamodb:*","Resource":"*"}""";

    @TestHTTPResource("/")
    URI server;
    @Inject
    AppSyncExecutionController execution;
    @Inject
    AppSyncService appSync;
    @InjectMock
    GraphqlSidecarClient sidecar;

    private final Deque<Runnable> cleanUps = new ArrayDeque<>();
    private final String suffix = UUID.randomUUID().toString();
    private final String table = "orders-" + suffix;
    private final String tableArn = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + table;
    private AppSyncClient client;
    private DynamoDbClient dynamoDb;
    private IamClient iam;
    private String apiId;
    private String sourceRole;

    @BeforeAll
    static void contentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createApi() {
        client = opened(AwsTestClients.create(AppSyncClient.builder(), "test", Region.of(REGION)));
        dynamoDb = opened(AwsTestClients.create(DynamoDbClient.builder(), "test", Region.of(REGION)));
        iam = opened(AwsTestClients.create(IamClient.builder(), "test", Region.of(REGION)));
        when(sidecar.callbackHost()).thenReturn(Optional.empty());
        when(sidecar.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> resolved(call.getArgument(6)));

        apiId = client.createGraphqlApi(r -> r.name("callers-" + suffix).authenticationType("AWS_IAM")
                .additionalAuthenticationProviders(p -> p.authenticationType("API_KEY"))).graphqlApi().apiId();
        cleanUps.push(() -> client.deleteGraphqlApi(r -> r.apiId(apiId)));
        client.startSchemaCreation(r -> r.apiId(apiId).definition(SdkBytes.fromUtf8String("""
                type Item @aws_iam @aws_api_key { id: String! owner: String }
                type Query { item: Item @aws_iam @aws_api_key }
                type Mutation { rename: Item }""")));
        await().atMost(Duration.ofSeconds(30)).until(() -> "SUCCESS".equals(
                client.getSchemaCreationStatus(r -> r.apiId(apiId)).statusAsString()));
        sourceRole = role("source", "appsync.amazonaws.com", NOTHING_ON_DYNAMODB);
        dataSource(true);
        resolver("Query", "item", """
                {"version":"2018-05-29","operation":"GetItem","key":{"id":{"S":"7"}}}""");
        resolver("Mutation", "rename", """
                {"version":"2018-05-29","operation":"UpdateItem","key":{"id":{"S":"7"}},
                 "update":{"expression":"SET #o = :o","expressionNames":{"#o":"owner"},
                           "expressionValues":{":o":{"S":"bea"}}}}""");
    }

    @AfterEach
    void cleanUp() {
        cleanUps.forEach(Runnable::run);
    }

    @Test
    void theCallersOwnPoliciesDecideAReadTheRoleIsDenied() {
        createTable(null);
        JsonPath read = query("item", user("reader", allow("dynamodb:GetItem", tableArn)));
        assertNull(read.get("errors"));
        assertEquals(Map.of("id", "7", "owner", "ana"), read.getMap("data.item"));
    }

    @Test
    void aCallerWithoutTheActionIsRefusedItThoughTheRoleHasIt() {
        createTable(null);
        policy(sourceRole, ANYTHING_ON_DYNAMODB);
        AwsBasicCredentials reader = user("reader", allow("dynamodb:GetItem", tableArn));

        JsonPath written = query("rename", reader);
        assertRefused(written, "rename", "dynamodb:UpdateItem");
        assertTrue(written.getString("errors[0].message").contains("user/reader-" + suffix), written.prettify());
        assertEquals("ana", dynamoDb.getItem(r -> r.tableName(table).key(Map.of("id", AttributeValue.fromS("7"))))
                .item().get("owner").s());

        assertRefused(query("item", user("nobody")), "item", "dynamodb:GetItem");
    }

    /** The key's policy leaves it to the account's policies, so each caller needs {@code kms:Decrypt} itself. */
    @Test
    void theCallerNeedsTheKeyOfTheTable() {
        KmsClient kms = opened(AwsTestClients.create(KmsClient.builder(), "test", Region.of(REGION)));
        String key = kms.createKey(r -> r.description("orders")).keyMetadata().arn();
        cleanUps.push(() -> kms.scheduleKeyDeletion(r -> r.keyId(key).pendingWindowInDays(7)));
        createTable(key);

        assertRefused(query("item", user("keyless", allow("dynamodb:GetItem", tableArn))), "item", "kms:Decrypt");
        JsonPath read = query("item", user("keyed", allow("dynamodb:GetItem", tableArn), allow("kms:Decrypt", key)));
        assertNull(read.get("errors"));
        assertEquals("ana", read.getString("data.item.owner"));
    }

    /** "subsequent FAS requests use the same aws:SourceIP condition key value", the one the caller's request had. */
    @Test
    void theRequestCarriesTheAddressTheCallersCameFrom() {
        createTable(null);
        String from = """
                {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                 "Condition":{"IpAddress":{"aws:SourceIp":"%s"}}}""";
        assertNull(query("item", user("here", from.formatted("127.0.0.0/8"))).get("errors"));
        assertRefused(query("item", user("elsewhere", from.formatted("203.0.113.0/24"))), "item", "dynamodb:GetItem");
    }

    @Test
    void anApiKeysCallerHasNoCredentialsToUse() {
        createTable(null);
        policy(sourceRole, ANYTHING_ON_DYNAMODB);
        String apiKey = client.createApiKey(r -> r.apiId(apiId)).apiKey().id();
        planned("item");

        JsonPath refused = given().header("x-api-key", apiKey).contentType("application/json").body(body("item"))
                .post("/v1/apis/" + apiId + "/graphql").then().statusCode(200).extract().jsonPath();
        assertNull(refused.get("data.item"));
        assertEquals("AccessDeniedException", refused.getString("errors[0].errorType"));

        client.updateDataSource(r -> r.apiId(apiId).name("Orders").type("AMAZON_DYNAMODB").serviceRoleArn(
                roleArn(sourceRole)).dynamodbConfig(d -> d.tableName(table).awsRegion(REGION)));
        given().header("x-api-key", apiKey).contentType("application/json").body(body("item"))
                .post("/v1/apis/" + apiId + "/graphql").then().statusCode(200)
                .body("data.item.owner", equalTo("ana"));
    }

    /** An EventBridge rule sends its target's mutation as the target's role, which is then the caller. */
    @Test
    void theRoleAServiceSendsAMutationAsIsItsCaller() {
        createTable(null);
        String target = role("target", "events.amazonaws.com", allow("dynamodb:GetItem", tableArn));
        planned("rename");

        Map<String, Object> refused = sentAs(target);
        assertEquals(REFUSED, error(refused).get("type"));
        assertTrue(String.valueOf(((Map<?, ?>) ((List<?>) refused.get("errors")).getFirst()).get("message"))
                .contains("dynamodb:UpdateItem"), refused.toString());

        policy(target, allow("dynamodb:UpdateItem", tableArn));
        assertEquals(Map.of("rename", Map.of("id", "7", "owner", "bea")), sentAs(target).get("data"));
    }

    private Map<String, Object> sentAs(String role) {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> execution.executeServiceMutation(apiId,
                "mutation { rename { id owner } }", Map.of(), new AppSyncAuthContext(Map.of(),
                        AppSyncAuth.AUTH_TYPE_IAM, AuthenticationType.AWS_IAM, Set.of(), appSync.getGraphqlApi(apiId),
                        null, REGION, ACCOUNT), roleArn(role), field -> true));
    }

    private static Map<?, ?> error(Map<String, Object> result) {
        return (Map<?, ?>) ((Map<?, ?>) ((List<?>) result.get("errors")).getFirst()).get("extensions");
    }

    private static void assertRefused(JsonPath answer, String field, String action) {
        assertNull(answer.get("data." + field), answer.prettify());
        assertEquals(1, answer.getList("errors").size(), answer.prettify());
        assertEquals(REFUSED, answer.getString("errors[0].errorType"), answer.prettify());
        assertEquals(List.of(field), answer.getList("errors[0].path"));
        assertTrue(answer.getString("errors[0].message").contains(action), answer.prettify());
    }

    /** What the sidecar makes of the one field each operation here has, answered by its resolver callback. */
    private static Map<String, Object> resolved(ResolveSpec resolve) {
        String type = resolve.fields().getFirst().typeName();
        String field = resolve.fields().getFirst().fieldName();
        JsonPath answer = given().header("Authorization", "Bearer " + resolve.token()).contentType("application/json")
                .body(Map.of("invocations", List.of(Map.of("id", "0", "typeName", type, "fieldName", field,
                        "path", List.of(field))))).post("/_floci/appsync/resolve")
                .then().statusCode(200).extract().jsonPath();
        Map<String, Object> data = new HashMap<>();
        data.put(field, answer.get("results[0].data"));
        Map<String, Object> result = new HashMap<>(Map.of("data", data));
        if (answer.get("results[0].error") != null) {
            result.put("errors", List.of(Map.of("message", answer.getString("results[0].error.message"),
                    "path", List.of(field), "extensions", Map.of("type", answer.getString("results[0].error.type")))));
        }
        return result;
    }

    /** The sidecar's plan of the operation, with the directives the schema has on its field. */
    private void planned(String field) {
        PlannedField planned = "item".equals(field) ? new PlannedField("Query", field, List.of(
                new PlannedDirective("aws_iam", Map.of()), new PlannedDirective("aws_api_key", Map.of())), List.of())
                : new PlannedField("Mutation", field, List.of(), List.of());
        when(sidecar.plan(any(), any(), any(), any())).thenReturn(new PlanResult(
                "item".equals(field) ? "QUERY" : "MUTATION", List.of(planned)));
    }

    private static String body(String field) {
        return "{\"query\":\"" + ("item".equals(field) ? "query" : "mutation") + " { " + field + " { id owner } }\"}";
    }

    @SuppressWarnings("deprecation")
    private JsonPath query(String field, AwsBasicCredentials caller) {
        planned(field);
        String body = body(field);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String path = "/v1/apis/" + apiId + "/graphql";
        SdkHttpFullRequest signed = Aws4Signer.create().sign(SdkHttpFullRequest.builder().protocol("http")
                .host(server.getHost()).port(server.getPort()).encodedPath(path).method(SdkHttpMethod.POST)
                .contentStreamProvider(() -> new ByteArrayInputStream(bytes)).build(), Aws4SignerParams.builder()
                .awsCredentials(caller).signingName("appsync").signingRegion(Region.of(REGION)).build());
        Map<String, String> headers = new HashMap<>();
        signed.headers().forEach((name, values) -> headers.put(name, String.join(",", values)));
        return given().headers(headers).contentType("application/json").body(body)
                .post(path).then().statusCode(200).extract().jsonPath();
    }

    private void createTable(String key) {
        dynamoDb.createTable(r -> {
            r.tableName(table).billingMode("PAY_PER_REQUEST")
                    .attributeDefinitions(a -> a.attributeName("id").attributeType("S"))
                    .keySchema(k -> k.attributeName("id").keyType("HASH"));
            if (key != null) {
                r.sseSpecification(s -> s.enabled(true).sseType("KMS").kmsMasterKeyId(key));
            }
        });
        cleanUps.push(() -> dynamoDb.deleteTable(r -> r.tableName(table)));
        dynamoDb.putItem(r -> r.tableName(table).item(Map.of("id", AttributeValue.fromS("7"),
                "owner", AttributeValue.fromS("ana"))));
    }

    private void dataSource(boolean callers) {
        client.createDataSource(r -> r.apiId(apiId).name("Orders").type("AMAZON_DYNAMODB")
                .serviceRoleArn(roleArn(sourceRole))
                .dynamodbConfig(d -> d.tableName(table).awsRegion(REGION).useCallerCredentials(callers)));
    }

    private void resolver(String type, String field, String request) {
        client.createResolver(r -> r.apiId(apiId).typeName(type).fieldName(field).kind("UNIT").dataSourceName("Orders")
                .requestMappingTemplate(request).responseMappingTemplate("""
                        #if($ctx.error)$util.error($ctx.error.message, $ctx.error.type)#end
                        $util.toJson($ctx.result)"""));
    }

    private AwsBasicCredentials user(String name, String... statements) {
        String user = name + "-" + suffix;
        iam.createUser(r -> r.userName(user));
        String policy = document(statements).replaceFirst("\\[", """
                [{"Effect":"Allow","Action":"appsync:GraphQL","Resource":"*"}""" + (statements.length == 0 ? "" : ","));
        iam.putUserPolicy(r -> r.userName(user).policyName("callers").policyDocument(policy));
        AccessKey key = iam.createAccessKey(r -> r.userName(user)).accessKey();
        cleanUps.push(() -> {
            iam.deleteAccessKey(r -> r.userName(user).accessKeyId(key.accessKeyId()));
            iam.deleteUserPolicy(r -> r.userName(user).policyName("callers"));
            iam.deleteUser(r -> r.userName(user));
        });
        return AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey());
    }

    private String role(String name, String service, String... statements) {
        String role = name + "-" + suffix;
        iam.createRole(r -> r.roleName(role).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"%s"}}]}""".formatted(service)));
        policy(role, statements);
        cleanUps.push(() -> {
            iam.deleteRolePolicy(r -> r.roleName(role).policyName("callers"));
            iam.deleteRole(r -> r.roleName(role));
        });
        return role;
    }

    private void policy(String role, String... statements) {
        iam.putRolePolicy(r -> r.roleName(role).policyName("callers").policyDocument(document(statements)));
    }

    private static String roleArn(String role) {
        return "arn:aws:iam::" + ACCOUNT + ":role/" + role;
    }

    private static String allow(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String document(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private <C extends AutoCloseable> C opened(C opened) {
        cleanUps.addLast(() -> {
            try {
                opened.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        return opened;
    }
}
