package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createUser;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * A request naming a secondary index acts on that index: a grant on the index alone allows it, as the developer guide's
 * policy for queries on an index does, and one on the table alone does not.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbIndexAuthorizationIntegrationTest {

    private static final String INDEX = "by-gsi";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @BeforeAll
    static void configureContentType() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource({"Query,false", "Query,true", "Scan,false", "Scan,true", "DescribeContributorInsights,false",
            "DescribeContributorInsights,true"})
    void aRequestNamingAnIndexNeedsAGrantOnThatIndexAndNoneOnItsTable(String operation, boolean tableByArn) {
        String table = table();
        String tableArn = "arn:aws:dynamodb:us-east-1:000000000000:table/" + table;
        String indexArn = tableArn + "/index/" + INDEX;
        String named = tableByArn ? tableArn : table;
        String onIndex = user(operation, indexArn);
        String onTable = user(operation, tableArn);

        json(onIndex, operation, request(operation, named, INDEX)).statusCode(200);
        refused(onTable, operation, request(operation, named, INDEX), indexArn);
        json(onTable, operation, request(operation, named, null)).statusCode(200);
        refused(onIndex, operation, request(operation, named, null), tableArn);
    }

    private void refused(String key, String operation, Map<String, Object> request, String resource) {
        json(key, operation, request).statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("dynamodb:" + operation + " on resource: " + resource + " because"));
    }

    private static Map<String, Object> request(String operation, String table, String index) {
        Map<String, Object> request = new HashMap<>(Map.of("TableName", table));
        if (index != null) {
            request.put("IndexName", index);
        }
        if ("Query".equals(operation)) {
            request.put("KeyConditionExpression", (index == null ? "pk" : "gsi_pk") + " = :value");
            request.put("ExpressionAttributeValues", Map.of(":value", Map.of("S", "a")));
        }
        return request;
    }

    private String user(String operation, String resource) {
        String name = "index-" + UUID.randomUUID();
        UserCredentials credentials = createUser(cleanup, endpoint.getPort(), auth("test", "iam"), name);
        putUserPolicy(endpoint.getPort(), auth("test", "iam"), name, "read", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dynamodb:%s","Resource":"%s"}]}
                """.formatted(operation, resource));
        return credentials.accessKeyId();
    }

    private String table() {
        String name = "index-" + UUID.randomUUID();
        cleanup.register(() -> json("test", "DeleteTable", Map.of("TableName", name)).statusCode(200));
        json("test", "CreateTable", Map.of("TableName", name,
                "AttributeDefinitions", List.of(Map.of("AttributeName", "pk", "AttributeType", "S"),
                        Map.of("AttributeName", "gsi_pk", "AttributeType", "S")),
                "KeySchema", List.of(Map.of("AttributeName", "pk", "KeyType", "HASH")),
                "GlobalSecondaryIndexes", List.of(Map.of("IndexName", INDEX,
                        "KeySchema", List.of(Map.of("AttributeName", "gsi_pk", "KeyType", "HASH")),
                        "Projection", Map.of("ProjectionType", "ALL"))),
                "BillingMode", "PAY_PER_REQUEST")).statusCode(200);
        return name;
    }

    private ValidatableResponse json(String key, String operation, Object body) {
        return given().port(endpoint.getPort()).header("Authorization", auth(key, "dynamodb"))
                .header("X-Amz-Target", "DynamoDB_20120810." + operation)
                .contentType("application/x-amz-json-1.0").body(body).post("/").then();
    }
}
