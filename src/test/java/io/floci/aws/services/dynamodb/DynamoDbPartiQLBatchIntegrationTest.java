package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.ClassFixturePort;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.JsonNodeFactory;

import java.net.URI;
import java.util.Arrays;
import java.util.stream.Collectors;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * BatchExecuteStatement either reads or writes, and names each item once: DynamoDB refuses another batch as a whole.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DynamoDbPartiQLBatchIntegrationTest {

    private static final String TABLE = "partiql-batch";
    private static final String OTHER_TABLE = "partiql-batch-other";
    private static final String MIXED = "Read and write requests together in the same batch is not supported.";
    private static final String DUPLICATES = "Provided list of item keys contains duplicates";

    /** RestAssured's port before {@link ClassFixturePort#pin}, put back once the class is done. */
    private int previousPort;

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    void createTables() {
        previousPort = ClassFixturePort.pin(baseUri);
        RestAssuredJsonUtils.configureAwsContentTypes();
        for (String table : new String[] {TABLE, OTHER_TABLE}) {
            ddb("CreateTable", """
                    {
                      "TableName": "%s",
                      "AttributeDefinitions": [{"AttributeName":"pk","AttributeType":"S"},
                                               {"AttributeName":"sk","AttributeType":"N"}],
                      "KeySchema": [{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"sk","KeyType":"RANGE"}],
                      "BillingMode": "PAY_PER_REQUEST"
                    }
                    """.formatted(table))
                .statusCode(200);
        }
        batch("INSERT INTO $T VALUE {'pk': 'kept', 'sk': 1, 'v': 'before'}",
                "INSERT INTO $T VALUE {'pk': 'kept', 'sk': 2, 'v': 'before'}")
            .statusCode(200);
    }

    @AfterAll
    void restoreThePort() {
        ClassFixturePort.restore(previousPort);
    }

    @Test
    void aBatchThatReadsAndWritesIsRefusedBeforeItWrites() {
        refused(MIXED, "SELECT * FROM $T WHERE pk = 'kept' AND sk = 1", "INSERT INTO $T VALUE {'pk': 'mixed', 'sk': 1}");
        refused(MIXED, "DELETE FROM $T WHERE pk = 'kept' AND sk = 1", "SELECT * FROM $T WHERE pk = 'kept' AND sk = 2");

        value("kept", 1).body("Item.v.S", equalTo("before"));
        value("mixed", 1).body("Item", nullValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            UPDATE $T SET v = 'x' WHERE pk = 'kept' AND sk = 1 | UPDATE $T SET v = 'y' WHERE pk = 'kept' AND sk = 1
            UPDATE $T SET v = 'x' WHERE pk = 'kept' AND sk = 1 AND v = 'other' | DELETE FROM $T WHERE sk = 1.0 AND pk = 'kept'
            INSERT INTO $T VALUE {'pk': 'new', 'sk': 1}        | DELETE FROM $T WHERE pk = 'new' AND sk = 1
            INSERT INTO $T VALUE {'pk': 'new', 'sk': 1}        | INSERT INTO $T VALUE {'sk': 1, 'pk': 'new', 'v': 2}
            SELECT * FROM $T WHERE pk = 'kept' AND sk = 1      | SELECT v FROM $T WHERE pk IN ['kept'] AND sk = 1
            """)
    void aBatchThatNamesAnItemTwiceIsRefusedBeforeItWrites(String first, String second) {
        String ofAnotherItem = first.startsWith("SELECT") ? "SELECT * FROM $T WHERE pk = 'kept' AND sk = 2"
                : "UPDATE $T SET v = 'x' WHERE pk = 'kept' AND sk = 2";
        refused(DUPLICATES, ofAnotherItem, first, second);

        value("kept", 1).body("Item.v.S", equalTo("before"));
        value("kept", 2).body("Item.v.S", equalTo("before"));
        value("new", 1).body("Item", nullValue());
    }

    @Test
    void theSameKeyInAnotherTableIsAnotherItem() {
        batch("INSERT INTO $T VALUE {'pk': 'both', 'sk': 1}",
                "INSERT INTO \"" + OTHER_TABLE + "\" VALUE {'pk': 'both', 'sk': 1}")
            .statusCode(200)
            .body("Responses.Error", equalTo(Arrays.asList(null, null)));
    }

    @Test
    void aStatementRefusedForItselfKeepsItsPlaceBesideTheOthers() {
        String partKey = "Where clause does not contain a mandatory equality on all key attributes";
        batch("SELECT FROM", "UPDATE $T SET v = 'x' WHERE pk = 'self'", "UPDATE $T SET v = 'x' WHERE pk = 'self'",
                "INSERT INTO $T VALUE {'pk': 'self', 'sk': 1}",
                "INSERT INTO \"partiql-batch-missing\" VALUE {'pk': 'self', 'sk': 1}",
                "INSERT INTO \"partiql-batch-missing\" VALUE {'pk': 'self', 'sk': 1}")
            .statusCode(200)
            .body("Responses[0].Error.Code", equalTo("ValidationError"))
            .body("Responses[1].Error.Message", equalTo(partKey))
            .body("Responses[2].Error.Message", equalTo(partKey))
            .body("Responses[3].Error", nullValue())
            .body("Responses[4].Error.Code", equalTo("ResourceNotFound"))
            .body("Responses[5].Error.Code", equalTo("ResourceNotFound"));
        value("self", 1).body("Item.pk.S", equalTo("self"));
    }

    @Test
    void aListOfPathsAfterOneRemoveIsRefused() {
        statement("INSERT INTO $T VALUE {'pk': 'remove', 'sk': 1, 'a': 1, 'b': 2, 'c': 3}").statusCode(200);

        statement("UPDATE $T REMOVE a, b WHERE pk = 'remove' AND sk = 1")
            .statusCode(400)
            .body("message", equalTo("Statement wasn't well formed, can't be processed: Unexpected token after expression"));
        value("remove", 1).body("Item.a.N", equalTo("1")).body("Item.b.N", equalTo("2"));

        statement("UPDATE $T REMOVE a REMOVE b WHERE pk = 'remove' AND sk = 1").statusCode(200);
        value("remove", 1)
            .body("Item.a", nullValue())
            .body("Item.b", nullValue())
            .body("Item.c.N", equalTo("3"));
    }

    private static void refused(String message, String... statements) {
        batch(statements)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(message));
    }

    private static ValidatableResponse batch(String... statements) {
        return ddb("BatchExecuteStatement", "{\"Statements\":["
                + Arrays.stream(statements).map(s -> "{\"Statement\":" + quoted(s) + "}").collect(Collectors.joining(","))
                + "]}");
    }

    private static ValidatableResponse statement(String partiql) {
        return ddb("ExecuteStatement", "{\"Statement\":" + quoted(partiql) + "}");
    }

    private static String quoted(String partiql) {
        return JsonNodeFactory.instance.textNode(partiql.replace("$T", "\"" + TABLE + "\"")).toString();
    }

    private static ValidatableResponse value(String pk, int sk) {
        return ddb("GetItem", """
                {"TableName":"%s","Key":{"pk":{"S":"%s"},"sk":{"N":"%d"}},"ConsistentRead":true}
                """.formatted(TABLE, pk, sk))
            .statusCode(200);
    }
}
