package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.node.JsonNodeFactory;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * PartiQL number literals as DynamoDB reads them: a point may lead, an exponent may follow,
 * and an exponent outside a 32-bit integer makes the statement ill formed.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbPartiQLNumberLiteralIntegrationTest {

    private static final String TABLE = "partiql-number-literals";
    private static final String NOT_WELL_FORMED = "Statement wasn't well formed, can't be processed: ";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void aLiteralWithNoLeadingDigitMatchesTheNumberItDenotes() {
        ddb("CreateTable", """
                {
                  "TableName": "%s",
                  "AttributeDefinitions": [{"AttributeName":"pk","AttributeType":"N"}],
                  "KeySchema": [{"AttributeName":"pk","KeyType":"HASH"}],
                  "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(TABLE))
            .statusCode(200);
        for (String pk : new String[] {"7.3", "-7.3", "7310000"}) {
            ddb("PutItem", """
                    {"TableName":"%s","Item":{"pk":{"N":"%s"}}}
                    """.formatted(TABLE, pk))
                .statusCode(200);
        }

        select(".73e1").body("Items.pk.N", contains("7.3"));
        select("-.73e1").body("Items.pk.N", contains("-7.3"));
        select("+.73e1").body("Items.pk.N", contains("7.3"));
        select("731e4").body("Items.pk.N", contains("7310000"));
        select("73100000e-1").body("Items.pk.N", contains("7310000"));
    }

    @Test
    @Order(2)
    void anInsertStoresTheNumberALiteralDenotes() {
        statement("INSERT INTO \"%s\" VALUE {'pk': .7325e1, 'tag': 'x'}".formatted(TABLE)).statusCode(200);
        statement("INSERT INTO \"%s\" VALUE {'pk': -.5, 'tag': 'x'}".formatted(TABLE)).statusCode(200);

        getItem("7.325").body("Item.tag.S", equalTo("x"));
        getItem("-0.5").body("Item.tag.S", equalTo("x"));
    }

    @Test
    @Order(3)
    void anExponentOutsideAnIntIsNotWellFormed() {
        for (String literal : new String[] {"1e2147483648", "1e-2147483648", "1.5e-2147483647", "1e99999999999"}) {
            select(literal)
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(NOT_WELL_FORMED));
        }
        statement("INSERT INTO \"%s\" VALUE {'pk': 1e2147483648}".formatted(TABLE))
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(NOT_WELL_FORMED));
    }

    @Test
    @Order(4)
    void aDecimalIsRoundedAndALiteralOutOfRangeIsRefusedBeforeAnyTableIsRead() {
        statement("INSERT INTO \"%s\" VALUE {'pk': 0.123456789123456789123456789123456789125}".formatted(TABLE))
            .statusCode(200);
        getItem("0.12345678912345678912345678912345678912")
            .body("Item.pk.N", equalTo("0.12345678912345678912345678912345678912"));

        statement("SELECT * FROM \"%s-never-created\" WHERE pk = 1e126".formatted(TABLE))
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(
                    "Number overflow. Attempting to store a number with magnitude larger than supported range under root"));
        String read = JsonNodeFactory.instance.textNode("SELECT * FROM \"%s\" WHERE pk = 1".formatted(TABLE)).toString();
        String write = JsonNodeFactory.instance.textNode(
                "INSERT INTO \"%s\" VALUE {'pk': 2, 'l': [1e-131]}".formatted(TABLE)).toString();
        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":" + read + "},{\"Statement\":" + write + "}]}")
            .statusCode(400)
            .body("message", equalTo("Validation failed in TransactStatements[1]: Number underflow. "
                    + "Attempting to store a number with magnitude smaller than supported range under root[0]"));
    }

    @Test
    @Order(5)
    void aNegativeZeroLiteralWithAPointOrAnExponentIsRefused() {
        String refused = "Negative zero decimal is not supported under key ";
        String insert = "INSERT INTO \"%s\" VALUE {'pk': 40, 'n': ".formatted(TABLE);
        int at = insert.length() + 2;
        refusal(insert + "-0.00}", refused + "root at 1:" + at + ":4");
        refusal(insert + "-0e5}", refused + "root at 1:" + at + ":3");
        refusal(insert + "{'x': -0.0}}", refused + "root.x at 1:" + (at + 6) + ":3");
        refusal(insert + "[1, -0.0]}", refused + "root[1] at 1:" + (at + 4) + ":3");
        refusal(insert + "<<-0.0>>}", refused + "root at 1:" + (at + 2) + ":3");
        String update = "UPDATE \"%s\" SET n = ".formatted(TABLE);
        refusal(update + "-0.0 WHERE pk = 40", refused + "root at 1:" + (update.length() + 2) + ":3");
        String select = "SELECT * FROM \"%s\" WHERE pk = ".formatted(TABLE);
        refusal(select + "-0.0", refused + "root at 1:" + (select.length() + 2) + ":3");
        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":"
                + JsonNodeFactory.instance.textNode("INSERT INTO \"%s\" VALUE {'pk': 41}".formatted(TABLE)) + "},{\"Statement\":"
                + JsonNodeFactory.instance.textNode(insert + "-0.0}") + "}]}")
            .statusCode(400)
            .body("message", equalTo("Validation failed in TransactStatements[1]: " + refused + "root at 1:" + at + ":3"));
        getItem("40").body("Item", nullValue());
        getItem("41").body("Item", nullValue());
    }

    @Test
    @Order(6)
    void aNegativeZeroWithoutAPointOrFromAParameterIsZero() {
        statement("INSERT INTO \"%s\" VALUE {'pk': 42, 'n': -0, 'm': -0.5}".formatted(TABLE)).statusCode(200);
        String insert = JsonNodeFactory.instance.textNode(
                "INSERT INTO \"%s\" VALUE {'pk': 43, 'n': ?}".formatted(TABLE)).toString();
        ddb("ExecuteStatement", "{\"Statement\":" + insert + ",\"Parameters\":[{\"N\":\"-0.0\"}]}").statusCode(200);

        getItem("42").body("Item.n.N", equalTo("0")).body("Item.m.N", equalTo("-0.5"));
        getItem("43").body("Item.n.N", equalTo("0"));
    }

    private static void refusal(String partiql, String message) {
        statement(partiql)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(message));
    }

    private static ValidatableResponse select(String literal) {
        return statement("SELECT * FROM \"%s\" WHERE pk = %s".formatted(TABLE, literal));
    }

    private static ValidatableResponse statement(String partiql) {
        String quoted = JsonNodeFactory.instance.textNode(partiql).toString();
        return ddb("ExecuteStatement", "{\"Statement\":" + quoted + ",\"ConsistentRead\":true}");
    }

    private static ValidatableResponse getItem(String pk) {
        return ddb("GetItem", """
                {"TableName":"%s","Key":{"pk":{"N":"%s"}},"ConsistentRead":true}
                """.formatted(TABLE, pk))
            .statusCode(200);
    }
}
