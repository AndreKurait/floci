package io.floci.aws.services.dynamodb;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.parsing.Parser;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

/** Global tables with multi-Region strong consistency, made and undone with UpdateTable. */
@QuarkusTest
class DynamoDbStrongConsistencyIntegrationTest {

    private static final String STRONG = ",\"MultiRegionConsistency\":\"STRONG\"";
    private static final String REPLICA_COUNT =
            "Unsupported replica count for global tables with MultiRegionConsistency set to STRONG.";

    @BeforeAll
    static void readTheJson10ResponsesAsJson() {
        RestAssured.registerParser("application/x-amz-json-1.0", Parser.JSON);
    }

    @Test
    void twoReplicasAndAWitnessAreAddedAndRemovedTogether() {
        String table = createTable("witness", "");

        update(table, replicas("Create", "us-east-2") + witness("Create", "us-west-2") + STRONG)
            .then().statusCode(200)
            .body("TableDescription.MultiRegionConsistency", is("STRONG"));

        describe(table).then().statusCode(200)
            .body("Table.MultiRegionConsistency", is("STRONG"))
            .body("Table.GlobalTableVersion", is("2019.11.21"))
            .body("Table.Replicas.RegionName", containsInAnyOrder("us-east-1", "us-east-2"))
            .body("Table.GlobalTableWitnesses.RegionName", contains("us-west-2"))
            .body("Table.GlobalTableWitnesses.WitnessStatus", contains("ACTIVE"));

        refused(update(table, replicas("Delete", "us-east-2")), REPLICA_COUNT);
        refused(update(table, witness("Delete", "us-west-2")), "At least one of ProvisionedThroughput");
        refused(update(table, replicas("Delete", "us-east-2") + witness("Delete", "eu-west-1")),
                REPLICA_COUNT);
        refused(update(table, replicas("Create", "eu-west-1")), REPLICA_COUNT);
        refused(update(table, replicas("Create", "us-east-2") + ",\"MultiRegionConsistency\":\"EVENTUAL\""),
                "which cannot be changed");
        refused(call("UpdateGlobalTable", "{\"GlobalTableName\":\"" + table + "\"" + replicas("Create", "eu-west-1")
                + "}"), REPLICA_COUNT);

        update(table, replicas("Delete", "us-east-2") + witness("Delete", "us-west-2")).then().statusCode(200);
        describe(table).then().statusCode(200)
            .body("Table.MultiRegionConsistency", nullValue())
            .body("Table.Replicas", nullValue())
            .body("Table.GlobalTableWitnesses", nullValue());

        update(table, replicas("Create", "eu-west-1", "ap-south-1") + STRONG).then().statusCode(200);
        describe(table).then().statusCode(200)
            .body("Table.Replicas.RegionName", containsInAnyOrder("us-east-1", "eu-west-1", "ap-south-1"))
            .body("Table.GlobalTableWitnesses", nullValue());
    }

    @Test
    void aGlobalTableThatNamesNoModeIsEventuallyConsistentAndStaysSo() {
        String table = createTable("eventual", "");
        update(table, replicas("Create", "eu-west-1")).then().statusCode(200);

        describe(table).then().body("Table.MultiRegionConsistency", is("EVENTUAL"));
        refused(update(table, replicas("Create", "us-east-2", "us-west-2") + STRONG), REPLICA_COUNT);
        refused(update(table, witness("Create", "us-west-2")), "At least one of ProvisionedThroughput");
        refused(update(table, replicas("Delete", "eu-west-1") + witness("Delete", "us-west-2")),
                "MultiRegionConsistency must be set as STRONG when GlobalTableWitnessUpdates parameter is present.");
        describe(table).then()
            .body("Table.MultiRegionConsistency", is("EVENTUAL"))
            .body("Table.Replicas.RegionName", containsInAnyOrder("us-east-1", "eu-west-1"));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "us-east-2, -, -, Unsupported replica count",
        "us-east-2, us-west-2, eu-west-1, Unsupported replica count",
        "us-east-2, -, us-east-2, Cannot target multiple regions with the same action",
        "us-east-2, -, us-east-1, Unsupported replica count",
        "us-east-2, sa-east-1, -, MultiRegionConsistency set to STRONG: [sa-east-1]",
        "us-east-2, -, us-west-1, MultiRegionConsistency set to STRONG: [us-west-1]"})
    void otherRegionsAreRefusedAndChangeNothing(String replica, String second, String witness, String message) {
        String table = createTable("regions", "");
        String replicas = second == null ? replicas("Create", replica) : replicas("Create", replica, second);

        refused(update(table, replicas + (witness == null ? "" : witness("Create", witness)) + STRONG), message);

        describe(table).then()
            .body("Table.Replicas", nullValue())
            .body("Table.MultiRegionConsistency", nullValue());
    }

    @ParameterizedTest
    @CsvSource({"true, must not also modify other fields", "false, must be the only operation in the request"})
    void anotherChangeBesideTheReplicasIsRefusedAndChangesNothing(boolean withWitness, String message) {
        String table = createTable("beside", "");
        String regions = withWitness ? replicas("Create", "us-east-2") + witness("Create", "us-west-2")
                : replicas("Create", "us-east-2", "us-west-2");

        refused(update(table, regions + STRONG + ",\"DeletionProtectionEnabled\":true"), message);

        describe(table).then()
            .body("Table.Replicas", nullValue())
            .body("Table.DeletionProtectionEnabled", is(false));
    }

    @Test
    void theRequestIsReadAsTheModelSays() {
        String table = createTable("shape", "");

        refused(update(table, STRONG), "At least one of ProvisionedThroughput");
        refused(update(table, replicas("Delete", "us-east-2") + STRONG), "Only Replica Create actions are supported");
        refused(update(table, replicas("Create", "us-east-2") + ",\"MultiRegionConsistency\":\"BOTH\""),
                "Value 'BOTH' at 'multiRegionConsistency' failed to satisfy constraint");
        refused(update(table, replicas("Create", "us-east-2") + ",\"GlobalTableWitnessUpdates\":[]" + STRONG),
                "'globalTableWitnessUpdates' failed to satisfy constraint");
        refused(update(table, replicas("Create", "us-east-2")
                + ",\"GlobalTableWitnessUpdates\":[{\"Create\":{}}]" + STRONG),
                "'globalTableWitnessUpdates.1.member.create.regionName'");
    }

    @Test
    void timeToLiveAndStrongConsistencyExcludeEachOther() {
        String table = createTable("ttl", "");
        String on = ",\"TimeToLiveSpecification\":{\"Enabled\":true,\"AttributeName\":\"expires\"}}";
        call("UpdateTimeToLive", "{\"TableName\":\"" + table + "\"" + on).then().statusCode(200);
        refused(update(table, replicas("Create", "us-east-2", "us-west-2") + STRONG), "Unsupported TimeToLive");

        String strong = strongTable("ttl2");
        refused(call("UpdateTimeToLive", "{\"TableName\":\"" + strong + "\"" + on), "Time to Live is not supported");
    }

    @Test
    void aTableWithALocalSecondaryIndexIsRefused() {
        String table = createTable("lsi", ",\"LocalSecondaryIndexes\":[{\"IndexName\":\"by-other\","
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"},"
                + "{\"AttributeName\":\"other\",\"KeyType\":\"RANGE\"}],"
                + "\"Projection\":{\"ProjectionType\":\"ALL\"}}]");

        refused(update(table, replicas("Create", "us-east-2", "us-west-2") + STRONG),
                "Unsupported local secondary indexes");
    }

    @Test
    void transactionsAreRefusedAndSingleWritesWork() {
        String table = strongTable("tx");
        String item = "{\"pk\":{\"S\":\"a\"},\"sk\":{\"S\":\"b\"}}";
        String named = "{\"TableName\":\"" + table + "\",";

        refused(call("TransactWriteItems", "{\"TransactItems\":[{\"Put\":" + named + "\"Item\":" + item + "}}]}"),
                "A transaction is not supported");
        refused(call("TransactGetItems", "{\"TransactItems\":[{\"Get\":" + named + "\"Key\":" + item + "}}]}"),
                "A transaction is not supported");
        refused(call("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"INSERT INTO \\\"" + table
                + "\\\" VALUE {'pk':'a','sk':'b'}\"}]}"), "A transaction is not supported");
        call("GetItem", named + "\"Key\":" + item + "}").then().statusCode(200).body("Item", nullValue());

        call("PutItem", named + "\"Item\":" + item + "}").then().statusCode(200);
        call("GetItem", named + "\"ConsistentRead\":true,\"Key\":" + item + "}").then().statusCode(200)
            .body("Item.pk.S", is("a"));
    }

    /** Only a replica of a global table with multi-Region eventual consistency leaves it as a table of its own. */
    @Test
    void aReplicaIsNotDisassociated() {
        String table = strongTable("apart");

        refused(update(table, ",\"DisassociationProtectionEnabled\":false"),
                "Disassociation protection is not supported");
        refused(update(table, ",\"ReplicaUpdates\":[{\"Disassociate\":{\"RegionName\":\"us-east-1\","
                + "\"DisassociationMode\":\"WAIT_FOR_REPLICATION\"}}]"), REPLICA_COUNT);
        describe(table).then().statusCode(200)
            .body("Table.MultiRegionConsistency", is("STRONG"))
            .body("Table.Replicas.RegionName", containsInAnyOrder("us-east-1", "us-east-2", "us-west-2"));
    }

    private static String strongTable(String prefix) {
        String table = createTable(prefix, "");
        update(table, replicas("Create", "us-east-2", "us-west-2") + STRONG).then().statusCode(200);
        return table;
    }

    private static String createTable(String prefix, String members) {
        String name = "mrsc-" + prefix + "-" + Long.toString(System.nanoTime(), 36);
        String other = members.isEmpty() ? "" : ",{\"AttributeName\":\"other\",\"AttributeType\":\"S\"}";
        call("CreateTable", "{\"TableName\":\"" + name + "\",\"AttributeDefinitions\":["
                + "{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"},"
                + "{\"AttributeName\":\"sk\",\"AttributeType\":\"S\"}" + other + "],"
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"},"
                + "{\"AttributeName\":\"sk\",\"KeyType\":\"RANGE\"}],"
                + "\"BillingMode\":\"PAY_PER_REQUEST\"" + members + "}")
            .then().statusCode(200);
        return name;
    }

    private static String replicas(String action, String... regions) {
        StringBuilder updates = new StringBuilder();
        for (String region : regions) {
            updates.append(updates.isEmpty() ? "" : ",").append(member(action, region));
        }
        return ",\"ReplicaUpdates\":[" + updates + "]";
    }

    private static String witness(String action, String region) {
        return ",\"GlobalTableWitnessUpdates\":[" + member(action, region) + "]";
    }

    private static String member(String action, String region) {
        return "{\"" + action + "\":{\"RegionName\":\"" + region + "\"}}";
    }

    private static Response update(String table, String members) {
        return call("UpdateTable", "{\"TableName\":\"" + table + "\"" + members + "}");
    }

    private static Response describe(String table) {
        return call("DescribeTable", "{\"TableName\":\"" + table + "\"}");
    }

    private static void refused(Response response, String message) {
        response.then().statusCode(400)
            .body("__type", is("ValidationException"))
            .body("message", containsString(message));
    }

    private static Response call(String target, String body) {
        return given()
            .header("X-Amz-Target", "DynamoDB_20120810." + target)
            .contentType("application/x-amz-json-1.0")
            .body(body.getBytes(StandardCharsets.UTF_8))
        .when().post("/");
    }
}
