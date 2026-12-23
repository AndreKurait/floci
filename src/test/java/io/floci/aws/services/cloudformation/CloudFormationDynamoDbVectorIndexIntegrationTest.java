package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The vector indexes of a table follow the template, one index an update. */
@QuarkusTest
class CloudFormationDynamoDbVectorIndexIntegrationTest {

    private static final String TABLE = "AWS::DynamoDB::Table";
    private static final String GLOBAL_TABLE = "AWS::DynamoDB::GlobalTable";
    private static final String UPDATED = "UPDATE_COMPLETE";
    private static final String ROLLED_BACK = "UPDATE_ROLLBACK_COMPLETE";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-vectors");

    @ParameterizedTest
    @ValueSource(strings = {TABLE, GLOBAL_TABLE})
    void theIndexesFollowTheTemplate(String type) {
        stack.create(template(type, "", index("first", 3)));
        assertEquals(List.of("first 3 COSINE KEYS_ONLY ACTIVE topic HASH"), indexes());

        stack.update(template(type, failingResourceAfter("Table"), ""), ROLLED_BACK);
        assertEquals(List.of("first 3 COSINE KEYS_ONLY ACTIVE topic HASH"), indexes());

        stack.update(template(type, "", index("first", 3) + "," + index("second", 3)), UPDATED);
        assertEquals(2, indexes().size());

        stack.update(template(type, "", index("second", 3)), UPDATED);
        assertEquals(List.of("second 3 COSINE KEYS_ONLY ACTIVE topic HASH"), indexes());
    }

    @ParameterizedTest
    @ValueSource(strings = {TABLE, GLOBAL_TABLE})
    void anUpdateThatChangesAnIndexOrTwoOfThemFails(String type) {
        stack.create(template(type, "", index("first", 3)));

        stack.update(template(type, "", index("first", 4)), ROLLED_BACK);
        stack.update(template(type, "", index("second", 3)), ROLLED_BACK);

        assertEquals(List.of("first 3 COSINE KEYS_ONLY ACTIVE topic HASH"), indexes());
    }

    private List<String> indexes() {
        return given().header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
                .contentType("application/x-amz-json-1.0").body("{\"TableName\":\"" + stack.name() + "\"}")
                .when().post("/").then().statusCode(200).extract().jsonPath().getList("Table.VectorIndexes.collect { "
                        + "it.IndexName + ' ' + it.Dimensions + ' ' + it.DistanceFunction + ' ' "
                        + "+ it.Projection.ProjectionType + ' ' + it.IndexStatus + ' ' + it.SearchSchema[0].AttributeName "
                        + "+ ' ' + it.SearchSchema[0].SearchSchemaElementType }");
    }

    private static String index(String name, int dimensions) {
        return """
                {"IndexName": "%s", "VectorAttribute": {"AttributeName": "embedding"}, "Dimensions": %d,
                 "DistanceFunction": "COSINE", "Projection": {"ProjectionType": "KEYS_ONLY"},
                 "SearchSchema": [{"AttributeName": "topic", "SearchSchemaElementType": "HASH"}]}"""
                .formatted(name, dimensions);
    }

    /** The local secondary index shows that the request that makes a table with vector indexes carries it as well. */
    private String template(String type, String more, String indexes) {
        return """
                {"Resources": {"Table": {"Type": "%s", "Properties": {"TableName": "%s", %s
                  "BillingMode": "PAY_PER_REQUEST",
                  "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"},
                    {"AttributeName": "date", "AttributeType": "S"}, {"AttributeName": "size", "AttributeType": "N"}%s],
                  "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}, {"AttributeName": "date", "KeyType": "RANGE"}],
                  "LocalSecondaryIndexes": [{"IndexName": "bySize", "Projection": {"ProjectionType": "INCLUDE",
                    "NonKeyAttributes": ["title"]}, "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"},
                    {"AttributeName": "size", "KeyType": "RANGE"}]}]%s}}%s}}
                """.formatted(type, stack.name(),
                GLOBAL_TABLE.equals(type) ? "\"Replicas\": [{\"Region\": \"us-east-1\"}]," : "",
                indexes.isEmpty() ? "" : ", {\"AttributeName\": \"topic\", \"AttributeType\": \"S\"}",
                indexes.isEmpty() ? "" : ", \"VectorIndexes\": [" + indexes + "]", more);
    }
}
