package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code MultiRegionConsistency} and {@code GlobalTableWitnesses} of a global table follow the template. */
@QuarkusTest
class CloudFormationDynamoDbStrongConsistencyIntegrationTest {

    private static final String UPDATED = "UPDATE_COMPLETE";
    private static final String ROLLED_BACK = "UPDATE_ROLLBACK_COMPLETE";
    private static final String STRONG = "\"MultiRegionConsistency\": \"STRONG\",";
    private static final String TTL =
            "\"TimeToLiveSpecification\": {\"AttributeName\": \"expires\", \"Enabled\": true},";
    private static final String WITH_WITNESS = "STRONG [us-east-1, us-east-2] witness us-west-2 ttl DISABLED";
    private static final String SINGLE = "EVENTUAL [us-east-1] witness null ttl ENABLED";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-mrsc");

    /** Time to Live is on only while the table is a single-Region one, so each change has to come in the right order. */
    @Test
    void theTableTakesAndGivesUpStrongConsistency() {
        stack.create(template(STRONG + witness("us-west-2"), "", "us-east-2"));
        assertEquals(WITH_WITNESS, table());

        stack.update(template(TTL, failingResourceAfter("Table")), ROLLED_BACK);
        assertEquals(WITH_WITNESS, table());

        stack.update(template(TTL, ""), UPDATED);
        assertEquals(SINGLE, table());

        stack.update(template(STRONG, failingResourceAfter("Table"), "eu-west-1", "us-east-2"), ROLLED_BACK);
        assertEquals(SINGLE, table());

        stack.update(template(STRONG, "", "eu-west-1", "us-east-2"), UPDATED);
        assertEquals("STRONG [eu-west-1, us-east-1, us-east-2] witness null ttl DISABLED", table());
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "STRONG, us-east-2, -",
        "STRONG, us-east-2, eu-west-1",
        "STRONG, eu-west-1, us-west-2",
        "STRONG, -, us-west-2",
        "STRONG, -, -",
        "EVENTUAL, us-east-2, us-west-2",
        "BOTH, us-east-2, us-west-2"})
    void anUpdateAwsRefusesFails(String mode, String replica, String witness) {
        stack.create(template(STRONG + witness("us-west-2"), "", "us-east-2"));

        stack.update(template("\"MultiRegionConsistency\": \"" + mode + "\"," + (witness == null ? "" : witness(witness)),
                "", replica == null ? new String[0] : new String[] {replica}), ROLLED_BACK);

        assertEquals(WITH_WITNESS, table());
    }

    @Test
    void anEventuallyConsistentGlobalTableStaysOne() {
        stack.create(template("", "", "us-east-2"));

        stack.update(template(STRONG + witness("us-west-2"), "", "us-east-2"), ROLLED_BACK);

        assertEquals("EVENTUAL [us-east-1, us-east-2] witness null ttl DISABLED", table());
    }

    private String table() {
        JsonPath table = call("DescribeTable");
        List<String> replicas = table.getList("Table.Replicas.RegionName", String.class).stream().sorted().toList();
        return table.getString("Table.MultiRegionConsistency") + " " + replicas + " witness "
                + table.getString("Table.GlobalTableWitnesses?.getAt(0)?.RegionName") + " ttl "
                + call("DescribeTimeToLive").getString("TimeToLiveDescription.TimeToLiveStatus");
    }

    private JsonPath call(String operation) {
        return given().header("X-Amz-Target", "DynamoDB_20120810." + operation)
                .contentType("application/x-amz-json-1.0").body("{\"TableName\":\"" + stack.name() + "\"}")
                .when().post("/").then().statusCode(200).extract().jsonPath();
    }

    private static String witness(String region) {
        return "\"GlobalTableWitnesses\": [{\"Region\": \"" + region + "\"}],";
    }

    private String template(String properties, String more, String... otherReplicas) {
        StringBuilder replicas = new StringBuilder("{\"Region\": {\"Ref\": \"AWS::Region\"}}");
        for (String region : otherReplicas) {
            replicas.append(", {\"Region\": \"").append(region).append("\"}");
        }
        return """
                {"Resources": {"Table": {"Type": "AWS::DynamoDB::GlobalTable", "Properties": {"TableName": "%s", %s
                  "BillingMode": "PAY_PER_REQUEST", "Replicas": [%s],
                  "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}]}}%s}}
                """.formatted(stack.name(), properties, replicas, more);
    }
}
