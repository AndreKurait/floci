package io.floci.aws.services.dynamodb;

import io.floci.aws.services.apigatewayv2.WebSocketTestSupport;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A service calling DynamoDB for a role makes that role "the principal ... accessing the table", which needs
 * {@code kms:Decrypt} on the table's customer managed key: a Step Functions task's, and an API Gateway integration's.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbKmsServiceCallerIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String JSON = "application/x-amz-json-1.0";
    private static final Map<String, Object> KEY = Map.of("pk", Map.of("S", "1"));

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private StepFunctionsTestClient states;
    private String key;
    private String table;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createEncryptedTable() {
        states = new StepFunctionsTestClient(baseUri.getPort(), cleanup);
        key = states.customerManagedKey(ACCOUNT);
        table = "kms-" + UUID.randomUUID();
        dynamoDb("CreateTable", Map.of("TableName", table, "BillingMode", "PAY_PER_REQUEST",
                "KeySchema", List.of(Map.of("AttributeName", "pk", "KeyType", "HASH")),
                "AttributeDefinitions", List.of(Map.of("AttributeName", "pk", "AttributeType", "S")),
                "SSESpecification", Map.of("Enabled", true, "SSEType", "KMS", "KMSMasterKeyId", key)));
        cleanup.register(() -> dynamoDb("DeleteTable", Map.of("TableName", table)));
    }

    @ParameterizedTest
    @CsvSource({
            "dynamodb:putItem,DynamoDB.AmazonDynamoDBException", "dynamodb:getItem,DynamoDB.AmazonDynamoDBException",
            "dynamodb:updateItem,DynamoDB.AmazonDynamoDBException",
            "dynamodb:deleteItem,DynamoDB.AmazonDynamoDBException",
            "aws-sdk:dynamodb:putItem,DynamoDb.DynamoDbException", "aws-sdk:dynamodb:query,DynamoDb.DynamoDbException"
    })
    void aTasksRoleNeedsDecryptOnTheTablesKey(String integration, String error) throws Exception {
        Response refused = run(integration, role());
        assertEquals("FAILED", refused.jsonPath().getString("status"), refused.asString());
        assertEquals(error, refused.jsonPath().getString("error"));
        String cause = refused.jsonPath().getString("cause");
        assertTrue(cause.contains("is not authorized to perform: kms:Decrypt on resource: " + key), cause);
        assertEquals(0, dynamoDb("Scan", Map.of("TableName", table)).jsonPath().getInt("Count"));

        Response answered = run(integration, role(decrypt()));
        assertEquals("SUCCEEDED", answered.jsonPath().getString("status"), answered.asString());
    }

    @Test
    void anIntegrationsRoleNeedsDecryptOnTheTablesKey() {
        Map<String, Object> request = Map.of("TableName", table, "Key", KEY);
        dynamoDb("PutItem", Map.of("TableName", table, "Item", KEY));
        String refusing = apiRole();
        Response refused = call(restApi(refusing), request);
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("assumed-role/" + refusing.substring(refusing.lastIndexOf('/') + 1)
                + " is not authorized to perform: kms:Decrypt on resource: " + key), refused.asString());

        Response answered = call(restApi(apiRole(decrypt())), request);
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals("1", answered.jsonPath().getString("Item.pk.S"));
    }

    /** {@code kms:Decrypt} on the key, for a call DynamoDB makes on the data of this table. */
    private Map<String, Object> decrypt() {
        return Map.of("Effect", "Allow", "Action", "kms:Decrypt", "Resource", key, "Condition", Map.of("StringEquals",
                Map.of("kms:ViaService", "dynamodb." + REGION + ".amazonaws.com",
                        "kms:EncryptionContext:aws:dynamodb:tableName", table)));
    }

    @SafeVarargs
    private static String withTable(Map<String, Object>... statements) {
        List<Map<String, Object>> all = new ArrayList<>(List.of(statements));
        all.add(Map.of("Effect", "Allow", "Action", "dynamodb:*", "Resource", "*"));
        return policy(all);
    }

    @SafeVarargs
    private String role(Map<String, Object>... statements) {
        return states.role(ACCOUNT, "dynamodb-kms-", STATES_TRUST, withTable(statements));
    }

    @SafeVarargs
    private String apiRole(Map<String, Object>... statements) {
        return WebSocketTestSupport.createRole(cleanup, baseUri.getPort(), ACCOUNT, "apigateway.amazonaws.com",
                withTable(statements));
    }

    private Response run(String integration, String role) throws Exception {
        String action = integration.substring(integration.lastIndexOf(':') + 1);
        Map<String, Object> parameters = switch (action) {
            case "putItem" -> Map.of("TableName", table, "Item", KEY);
            case "query" -> Map.of("TableName", table, "KeyConditionExpression", "pk = :pk",
                    "ExpressionAttributeValues", Map.of(":pk", Map.of("S", "1")));
            case "updateItem" -> Map.of("TableName", table, "Key", KEY, "UpdateExpression", "SET v = :v",
                    "ExpressionAttributeValues", Map.of(":v", Map.of("S", "x")));
            default -> Map.of("TableName", table, "Key", KEY);
        };
        String machine = states.machine(ACCOUNT, "dynamodb-kms-", Map.of("Type", "Task", "Resource",
                "arn:aws:states:::" + integration, "Parameters", parameters, "End", true), role);
        return states.terminal(ACCOUNT, states.start(ACCOUNT, machine, "{}"), 20);
    }

    private Response dynamoDb(String action, Map<String, Object> body) {
        Response response = states.json(ACCOUNT, "dynamodb", "DynamoDB_20120810." + action, JSON, body);
        response.then().statusCode(200);
        return response;
    }

    /** A REST API whose {@code POST /call} passes its body to GetItem and a refusal through as 400. */
    private String restApi(String role) {
        String api = create("/restapis", Map.of("name", "dynamodb-api"), "id");
        cleanup.register(() -> management().delete("/restapis/" + api));
        String root = management().get("/restapis/" + api + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String resource = create("/restapis/" + api + "/resources/" + root, Map.of("pathPart", "call"), "id");
        String method = "/restapis/" + api + "/resources/" + resource + "/methods/POST";
        put(method, Map.of("authorizationType", "NONE"));
        put(method + "/integration", Map.of("type", "AWS", "httpMethod", "POST", "credentials", role,
                "uri", "arn:aws:apigateway:" + REGION + ":dynamodb:action/GetItem"));
        for (String status : List.of("200", "400")) {
            put(method + "/responses/" + status, Map.of());
            put(method + "/integration/responses/" + status,
                    Map.of("selectionPattern", "200".equals(status) ? "" : status));
        }
        String deployment = create("/restapis/" + api + "/deployments", Map.of(), "id");
        create("/restapis/" + api + "/stages", Map.of("stageName", "dev", "deploymentId", deployment), "stageName");
        return api;
    }

    private Response call(String api, Map<String, Object> body) {
        return given().port(baseUri.getPort()).contentType("application/json").body(body)
                .post("/restapis/" + api + "/dev/_user_request_/call");
    }

    private RequestSpecification management() {
        return WebSocketTestSupport.signed(ACCOUNT, REGION, "apigateway").port(baseUri.getPort());
    }

    private String create(String path, Map<String, Object> body, String idMember) {
        return management().contentType(ContentType.JSON).body(new HashMap<>(body)).post(path)
                .then().statusCode(201).extract().path(idMember);
    }

    private void put(String path, Map<String, Object> body) {
        management().contentType(ContentType.JSON).body(new HashMap<>(body)).put(path).then().statusCode(201);
    }
}
