package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * The checks UpdateTableReplicaAutoScaling and DescribeTableReplicaAutoScaling make before and around the table, with
 * the order and the wording AWS gave when measured: the model, then the semantic parameters, then the
 * table, which must be a global table.
 */
@QuarkusTest
class DynamoDbReplicaAutoScalingAwsValidationIntegrationTest {
    private static final String POLICY =
            "\"ScalingPolicyUpdate\": {\"TargetTrackingScalingPolicyConfiguration\": {\"TargetValue\": %s}}";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aTableThatIsNotGlobalDoesNotExistToBothOperations() {
        String table = createTable("ras-aws-plain");
        for (String action : new String[] {"DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling"}) {
            String body = "UpdateTableReplicaAutoScaling".equals(action)
                    ? update(table, write("1", "5", POLICY.formatted("50"))) : "{\"TableName\": \"" + table + "\"}";
            notFound(ddb(action, body), table);
        }
        // Once it has a replica it is one.
        makeGlobal(table);
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200);
    }

    @Test
    void theSemanticChecksComeBeforeTheTableIsLookedFor() {
        String missing = "ras-aws-missing-" + Long.toString(System.nanoTime(), 36);
        semantic(ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + missing + "\"}"), missing,
                " because at least one update parameter must be specified.");
        notFound(ddb("UpdateTableReplicaAutoScaling", update(missing, write("1", "5", POLICY.formatted("50")))), missing);
    }

    @Test
    void theModelComesBeforeTheSemanticChecks() {
        String table = globalTable("ras-aws-model");
        // MinimumUnits 0 breaks the model's lower bound, and the update also lacks its policy.
        ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": "
                + "{\"MinimumUnits\": 0, \"MaximumUnits\": 5}"))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", containsString("1 validation error detected"))
            .body("message", containsString("minimumUnits"));
    }

    @Test
    void everySettingsUpdateNeedsItsBoundsAndAPolicyUnlessItDisablesAutoScaling() {
        String table = globalTable("ras-aws-three");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": {}")),
                table, ": Parameters 'MaximumUnits', 'ScalingPolicyUpdate', 'MinimumUnits' are required unless auto "
                        + "scaling is being disabled.");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": "
                + "{\"MinimumUnits\": 1, \"MaximumUnits\": 5}")),
                table, ": Parameters 'ScalingPolicyUpdate' are required unless auto scaling is being disabled.");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": "
                + "{\"MinimumUnits\": 1, " + POLICY.formatted("50") + "}")),
                table, ": Parameters 'MaximumUnits' are required unless auto scaling is being disabled.");
        // A read update on a replica and a global secondary index are held to the same.
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"ReplicaUpdates\": [{\"RegionName\": \"eu-west-1\", "
                + "\"ReplicaProvisionedReadCapacityAutoScalingUpdate\": {\"MinimumUnits\": 1, \"MaximumUnits\": 5}}]")),
                table, ": Parameters 'ScalingPolicyUpdate' are required unless auto scaling is being disabled.");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"GlobalSecondaryIndexUpdates\": [{\"IndexName\": "
                + "\"byV\", \"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": 1}}]")),
                table, ": Parameters 'MaximumUnits', 'ScalingPolicyUpdate' are required unless auto scaling is being "
                        + "disabled.");
        // Nothing was changed by the refused ones.
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings",
                    equalTo(Map.of("AutoScalingDisabled", true, "ScalingPolicies", List.of())));
        // Turning auto scaling off needs none of the three once there is a target to turn off.
        ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", POLICY.formatted("50")))).statusCode(200);
        ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": "
                + "{\"AutoScalingDisabled\": true}")).statusCode(200);
        // An empty member of the global secondary index or replica lists names what it lacks.
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"GlobalSecondaryIndexUpdates\": "
                + "[{\"IndexName\": \"byV\"}]")), table, " because at least one update parameter must be specified for "
                + "global secondary index with name: ‘byV’.");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"ReplicaUpdates\": [{\"RegionName\": "
                + "\"eu-west-1\"}]")), table, " because at least one update parameter must be specified for region: "
                + "‘eu-west-1’.");
    }

    @Test
    void boundsAndTargetValueAreChecked() {
        String table = globalTable("ras-aws-bounds");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "2147483648", POLICY.formatted("50")))),
                table, ": Parameters 'MinimumUnits' and 'MaximumUnits' must not exceed 2147483647.");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("2147483648", "5", POLICY.formatted("50")))),
                table, ": Parameters 'MinimumUnits' and 'MaximumUnits' must not exceed 2147483647.");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", POLICY.formatted("0")))),
                table, ": Parameter 'TargetValue' must be greater than 0.");
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", POLICY.formatted("-3")))),
                table, ": Parameter 'TargetValue' must be greater than 0.");
        for (String value : new String[] {"9.9", "90.1", "100"}) {
            semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", POLICY.formatted(value)))),
                    table, ": Parameter 'TargetValue' must be between 10.0 and 90.0.");
        }
        // The edges of the target value are accepted.
        for (String value : new String[] {"10", "90"}) {
            ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", POLICY.formatted(value)))).statusCode(200);
        }
        // So is the largest bound: the checks let it through to the table lookup (AWS answers a table that is not
        // global with the not-found for a maximum of 2147483647). A global table is not given it here: Floci applies
        // a registered bound to the table's provisioned capacity at once, which the account's per-table maximum refuses.
        String plain = createTable("ras-aws-edge");
        for (String[] bounds : new String[][] {{"1", "2147483647"}, {"2147483647", "2147483647"}}) {
            notFound(ddb("UpdateTableReplicaAutoScaling", update(plain, write(bounds[0], bounds[1],
                    POLICY.formatted("50")))), plain);
        }
    }

    @Test
    void aFractionalBoundIsTruncatedTowardZeroBeforeItIsCheckedAndStored() {
        String table = globalTable("ras-aws-trunc");
        String settings = "TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings";
        // Measured on AWS: the bounds are whole numbers, cut toward zero, not rounded and not refused.
        String[][] cases = {{"1.5", "3", "1", "3"}, {"2.5", "3", "2", "3"}, {"1.9", "3", "1", "3"},
                {"1", "2.7", "1", "2"}, {"2.999", "3", "2", "3"}};
        for (String[] bounds : cases) {
            ddb("UpdateTableReplicaAutoScaling", update(table, write(bounds[0], bounds[1], POLICY.formatted("50"))))
                .statusCode(200);
            ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
                .body(settings + ".MinimumUnits", equalTo(Integer.parseInt(bounds[2])))
                .body(settings + ".MaximumUnits", equalTo(Integer.parseInt(bounds[3])));
        }
    }

    @Test
    void aMinimumTruncatedBelowOneIsRefusedWithTheTruncatedValue() {
        String table = globalTable("ras-aws-trunc-low");
        // 0.5 is cut to 0 before the model's lower bound is checked, so the message quotes 0, as AWS words it.
        ddb("UpdateTableReplicaAutoScaling", update(table, write("0.5", "3", POLICY.formatted("50"))))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '0' at "
                    + "'provisionedWriteCapacityAutoScalingUpdate.minimumUnits' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 1"))
            .body("message", not(containsString("0.5")));
        // The refused update changed nothing.
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings",
                    equalTo(Map.of("AutoScalingDisabled", true, "ScalingPolicies", List.of())));
    }

    @Test
    void theMinimumIsComparedWithTheMaximumAfterBothAreTruncated() {
        String table = globalTable("ras-aws-trunc-order");
        // Unmeasured: the truncation is the number's conversion to a long, so the comparison sees 1 and 1.
        ddb("UpdateTableReplicaAutoScaling", update(table, write("1.9", "1.5", POLICY.formatted("50")))).statusCode(200);
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("2.1", "1.9", POLICY.formatted("50")))),
                table, ": Parameter 'MaximumUnits' must be greater than or equal to 'MinimumUnits'.");
    }

    @Test
    void whatAwsAcceptsIsAccepted() {
        String table = globalTable("ras-aws-lenient");
        // A fractional bound, booleans given as strings, and cooldowns of any size.
        ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": "
                + "{\"MinimumUnits\": 1.5, \"MaximumUnits\": 8, \"AutoScalingDisabled\": \"false\", "
                + "\"ScalingPolicyUpdate\": {\"TargetTrackingScalingPolicyConfiguration\": "
                + "{\"TargetValue\": 50, \"DisableScaleIn\": \"true\", \"ScaleInCooldown\": 100000, "
                + "\"ScaleOutCooldown\": -5}}}"))
            .statusCode(200);
    }

    @Test
    void anEmptyPolicyNameAndAnyRoleAreRefused() {
        String table = globalTable("ras-aws-refused");
        ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": "
                + "{\"MinimumUnits\": 1, \"MaximumUnits\": 5, \"ScalingPolicyUpdate\": {\"PolicyName\": \"\", "
                + "\"TargetTrackingScalingPolicyConfiguration\": {\"TargetValue\": 50}}}"))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", containsString("2 validation errors detected"))
            .body("message", containsString("Member must have length greater than or equal to 1"))
            .body("message", containsString("Member must satisfy regular expression pattern: \\p{Print}+"));
        for (String role : new String[] {"not-an-arn", "arn:aws:iam::000000000000:role/aws-service-role/"
                + "dynamodb.application-autoscaling.amazonaws.com/AWSServiceRoleForApplicationAutoScaling_DynamoDBTable"}) {
            semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"ProvisionedWriteCapacityAutoScalingUpdate\": "
                    + "{\"MinimumUnits\": 1, \"MaximumUnits\": 5, \"AutoScalingRoleArn\": \"" + role + "\", "
                    + POLICY.formatted("50") + "}")),
                    table, ": Parameter 'AutoScalingRoleArn' \u2018" + role + "\u2019 is not supported.");
        }
    }

    @Test
    void aMinimumAboveTheMaximumAndRepeatedEntriesAreRefusedAndNothingIsApplied() {
        String table = globalTable("ras-aws-atomic");
        ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "2", POLICY.formatted("50")))).statusCode(200);
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("5", "3", POLICY.formatted("50")))),
                table, ": Parameter 'MaximumUnits' must be greater than or equal to 'MinimumUnits'.");
        // min = max is accepted
        ddb("UpdateTableReplicaAutoScaling", update(table, write("3", "3", POLICY.formatted("50")))).statusCode(200);
        String index = "{\"IndexName\": \"byV\", " + write("1", "2", POLICY.formatted("50")) + "}";
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, write("6", "9", POLICY.formatted("50")) + ", "
                + "\"GlobalSecondaryIndexUpdates\": [" + index + ", " + index + "]")),
                table, " because the global secondary indexes with names: \u2018[byV]\u2019 were specified more than once.");
        String read = "\"ReplicaProvisionedReadCapacityAutoScalingUpdate\": {\"MinimumUnits\": 1, \"MaximumUnits\": 2, "
                + POLICY.formatted("50") + "}";
        semantic(ddb("UpdateTableReplicaAutoScaling", update(table, "\"ReplicaUpdates\": [{\"RegionName\": \"eu-west-1\", "
                + read + "}, {\"RegionName\": \"eu-west-1\", " + read + "}]")),
                table, " because the regions: \u2018[eu-west-1]\u2019 were specified more than once.");
        // A write that is fine next to a Region holding no replica, or an index that does not exist, is not applied.
        ddb("UpdateTableReplicaAutoScaling", update(table, write("6", "9", POLICY.formatted("50")) + ", "
                + "\"ReplicaUpdates\": [{\"RegionName\": \"ap-south-1\", " + read + "}]"))
            .statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"))
            .body("message", equalTo(prefix(table) + " because a replica does not exist in regions: "
                    + "\u2018[ap-south-1]\u2019."));
        ddb("UpdateTableReplicaAutoScaling", update(table, write("6", "9", POLICY.formatted("50")) + ", "
                + "\"GlobalSecondaryIndexUpdates\": [{\"IndexName\": \"nope\", " + write("1", "2", POLICY.formatted("50"))
                + "}]"))
            .statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"))
            .body("message", equalTo(prefix(table) + " because the global secondary indexes with names: "
                    + "\u2018[nope]\u2019 do not exist."));
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".MaximumUnits", equalTo(3));
    }

    @Test
    void anUpdateReplacesThePolicyOfADimensionAndNamesItAsAwsDoesWhenNoneIsGiven() {
        String table = globalTable("ras-aws-policy");
        String named = "\"ScalingPolicyUpdate\": {\"PolicyName\": \"mine\", \"TargetTrackingScalingPolicyConfiguration\": "
                + "{\"TargetValue\": 60}}";
        String path = "TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                + ".ScalingPolicies.PolicyName";
        ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", named))).statusCode(200)
            .body(path, contains("mine"));
        ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", POLICY.formatted("50")))).statusCode(200)
            .body(path, contains("DynamoDBWriteCapacityUtilization:table/" + table));
    }

    @Test
    void anotherAccountsTableIsRefusedBeforeAnythingElse() {
        String table = globalTable("ras-aws-owner");
        ddb("UpdateTableReplicaAutoScaling", update("arn:aws:dynamodb:us-east-1:111122223333:table/" + table,
                write("1", "5", POLICY.formatted("50"))))
            .statusCode(400)
            .body("__type", endsWith("AccessDeniedException"));
    }

    @Test
    void anArnOfAnotherRegionIsRefusedAsInvalid() {
        String table = globalTable("ras-aws-region");
        String arn = "arn:aws:dynamodb:eu-west-1:000000000000:table/" + table;
        for (String action : new String[] {"DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling"}) {
            ddb(action, "UpdateTableReplicaAutoScaling".equals(action)
                    ? update(arn, write("1", "5", POLICY.formatted("50"))) : "{\"TableName\": \"" + arn + "\"}")
                .statusCode(400)
                .body("__type", endsWith("ValidationException"))
                .body("message", equalTo("1 validation error detected: Invalid AWS region in '" + arn + "'"));
        }
    }

    private static String prefix(String table) {
        return "Failed to update settings for global table with name: ‘" + table + "’";
    }

    private static void semantic(ValidatableResponse response, String table, String tail) {
        response.statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(prefix(table) + tail));
    }

    private static void notFound(ValidatableResponse response, String table) {
        response.statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"))
            .body("message", equalTo("Global table with name: '" + table + "' does not exist."));
    }

    private static String write(String min, String max, String policy) {
        return "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": " + min + ", \"MaximumUnits\": " + max
                + ", " + policy + "}";
    }

    private static String update(String table, String members) {
        return "{\"TableName\": \"" + table + "\", " + members + "}";
    }

    private static String globalTable(String prefix) {
        String table = createTable(prefix);
        makeGlobal(table);
        return table;
    }

    private static void makeGlobal(String table) {
        ddb("UpdateTable", "{\"TableName\": \"" + table + "\", \"ReplicaUpdates\": [{\"Create\": "
                + "{\"RegionName\": \"eu-west-1\"}}]}").statusCode(200);
    }

    private static String createTable(String prefix) {
        String table = prefix + "-" + Long.toString(System.nanoTime(), 36);
        ddb("CreateTable", """
                {
                  "TableName": "%s",
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"},
                                           {"AttributeName": "v", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5},
                  "GlobalSecondaryIndexes": [{
                    "IndexName": "byV",
                    "KeySchema": [{"AttributeName": "v", "KeyType": "HASH"}],
                    "Projection": {"ProjectionType": "ALL"},
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}
                  }]
                }""".formatted(table)).statusCode(200);
        return table;
    }
}
