package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

/** DescribeTableReplicaAutoScaling and UpdateTableReplicaAutoScaling, read and written through Application Auto Scaling. */
@QuarkusTest
class DynamoDbReplicaAutoScalingIntegrationTest {

    private static final String SERVICE_LINKED_ROLE = "/aws-service-role/dynamodb.application-autoscaling.amazonaws.com/"
            + "AWSServiceRoleForApplicationAutoScaling_DynamoDBTable";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void writeSettingsReachEveryReplicaAndReadSettingsStayOnTheirOwn() {
        String table = globalTable("ras-split", "us-east-2");

        ValidatableResponse updated = ddb("UpdateTableReplicaAutoScaling", """
                {
                  "TableName": "%s",
                  "ProvisionedWriteCapacityAutoScalingUpdate": {
                    "MinimumUnits": 10, "MaximumUnits": 100,
                    "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 80}}
                  },
                  "GlobalSecondaryIndexUpdates": [
                    {"IndexName": "byV", "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 2, "MaximumUnits": 20,
                      "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50}}}}
                  ],
                  "ReplicaUpdates": [{
                    "RegionName": "us-east-2",
                    "ReplicaProvisionedReadCapacityAutoScalingUpdate": {
                      "MinimumUnits": 5, "MaximumUnits": 40,
                      "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70, "ScaleInCooldown": 60}}
                    }
                  }]
                }""".formatted(table)).statusCode(200);
        String describeBody = "{\"TableName\": \"" + table + "\"}";
        for (ValidatableResponse response : new ValidatableResponse[] {updated,
                ddb("DescribeTableReplicaAutoScaling", describeBody).statusCode(200)}) {
            response
                .body("TableAutoScalingDescription.TableName", equalTo(table))
                .body("TableAutoScalingDescription.TableStatus", equalTo("ACTIVE"))
                .body("TableAutoScalingDescription.Replicas.RegionName", contains("us-east-1", "us-east-2"))
                .body("TableAutoScalingDescription.Replicas.ReplicaStatus", contains("ACTIVE", "ACTIVE"))
                .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".MinimumUnits", contains(10, 10))
                .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".MaximumUnits", contains(100, 100))
                .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".AutoScalingRoleArn", endsWith(SERVICE_LINKED_ROLE))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].PolicyName",
                        equalTo("DynamoDBWriteCapacityUtilization:table/" + table))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.TargetValue", equalTo(80.0f))
                // Read settings were given for us-east-2 alone.
                .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedReadCapacityAutoScalingSettings",
                        equalTo(Map.of("AutoScalingDisabled", true, "ScalingPolicies", List.of())))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedReadCapacityAutoScalingSettings"
                        + ".MinimumUnits", equalTo(5))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedReadCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].PolicyName", equalTo("DynamoDBReadCapacityUtilization:table/" + table))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedReadCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.ScaleInCooldown", equalTo(60))
                .body("TableAutoScalingDescription.Replicas.GlobalSecondaryIndexes.IndexName",
                        contains(contains("byV"), contains("byV")))
                .body("TableAutoScalingDescription.Replicas[1].GlobalSecondaryIndexes[0].IndexStatus", equalTo("ACTIVE"))
                .body("TableAutoScalingDescription.Replicas[1].GlobalSecondaryIndexes[0]"
                        + ".ProvisionedWriteCapacityAutoScalingSettings.MinimumUnits", equalTo(2))
                .body("TableAutoScalingDescription.Replicas[1].GlobalSecondaryIndexes[0]"
                        + ".ProvisionedWriteCapacityAutoScalingSettings.ScalingPolicies.PolicyName",
                        contains("DynamoDBWriteCapacityUtilization:table/" + table + "/index/byV"));
        }

        // Application Auto Scaling, asked in the replica's own region, holds what the update made.
        autoScaling("us-east-2", "DescribeScalableTargets",
                "{\"ServiceNamespace\": \"dynamodb\", \"ResourceIds\": [\"table/" + table + "\"]}")
            .body("ScalableTargets.ScalableDimension",
                    contains("dynamodb:table:ReadCapacityUnits", "dynamodb:table:WriteCapacityUnits"))
            .body("ScalableTargets.MinCapacity", contains(5, 10));
        autoScaling("us-east-2", "DescribeScalingPolicies",
                "{\"ServiceNamespace\": \"dynamodb\", \"ResourceId\": \"table/" + table + "\","
                        + " \"ScalableDimension\": \"dynamodb:table:WriteCapacityUnits\"}")
            .body("ScalingPolicies[0].PolicyType", equalTo("TargetTrackingScaling"))
            .body("ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.PredefinedMetricSpecification"
                    + ".PredefinedMetricType", equalTo("DynamoDBWriteCapacityUtilization"));
    }

    @Test
    void disablingAutoScalingDeregistersTheTargetAndEnablingItAgainRegistersANewOne() {
        String table = globalTable("ras-off", "eu-west-1");
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 1, "MaximumUnits": 5,
                 "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50}}}}
                """.formatted(table)).statusCode(200)
            .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", nullValue());

        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"AutoScalingDisabled": true}}
                """.formatted(table)).statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", contains(true, true))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".MaximumUnits", contains(nullValue(), nullValue()))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".ScalingPolicies", contains(empty(), empty()));
        // The target is gone from Application Auto Scaling, in the replica's Region too.
        for (String targetRegion : new String[] {"us-east-1", "eu-west-1"}) {
            autoScaling(targetRegion, "DescribeScalableTargets",
                    "{\"ServiceNamespace\": \"dynamodb\", \"ResourceIds\": [\"table/" + table + "\"]}")
                .body("ScalableTargets", empty());
        }

        // The request check lets a boolean through as the quoted word in any case, and it means the same.
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"AutoScalingDisabled": "FALSE",
                 "MinimumUnits": 2, "MaximumUnits": 6,
                 "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50, "DisableScaleIn": "True"}}}}
                """.formatted(table)).statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", contains(nullValue(), nullValue()))
            .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.DisableScaleIn", equalTo(true));
    }

    @Test
    void aTableWithNoReplicasIsNotAGlobalTable() {
        String table = name("ras-plain");
        createTable(table);
        notFound(ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}"), table);
        // An update is checked before the table is looked up, so this one is complete.
        notFound(ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "2", POLICY.formatted("50")))), table);
    }

    @Test
    void aRefusedUpdateChangesNoReplica() {
        String table = globalTable("ras-refused", "us-west-2");
        String policy = "\"ScalingPolicyUpdate\": {\"TargetTrackingScalingPolicyConfiguration\": {\"TargetValue\": 50}}";
        String validWrite = "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": 3, \"MaximumUnits\": 9, " + policy + "}";

        ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\", " + validWrite + ", "
                + "\"ReplicaUpdates\": [{\"RegionName\": \"eu-west-3\", "
                + "\"ReplicaProvisionedReadCapacityAutoScalingUpdate\": {\"MinimumUnits\": 1, \"MaximumUnits\": 2, " + policy + "}}]}")
            .statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"))
            .body("message", equalTo("Failed to update settings for global table with name: \u2018" + table
                    + "\u2019 because a replica does not exist in regions: \u2018[eu-west-3]\u2019."));
        ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\", " + validWrite + ", "
                + "\"GlobalSecondaryIndexUpdates\": [{\"IndexName\": \"noSuchIndex\", "
                + "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": 1, \"MaximumUnits\": 2, " + policy + "}}]}")
            .statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"))
            .body("message", equalTo("Failed to update settings for global table with name: \u2018" + table
                    + "\u2019 because the global secondary indexes with names: \u2018[noSuchIndex]\u2019 do not exist."));
        // Every settings update needs its bounds and a scaling policy (AWS, measured), not only a new target.
        ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\", "
                + "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": 3}}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Failed to update settings for global table with name: \u2018" + table
                    + "\u2019: Parameters 'MaximumUnits', 'ScalingPolicyUpdate' are required unless auto scaling is "
                    + "being disabled."));

        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas.RegionName", contains("us-east-1", "us-west-2"))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", contains(true, true));
    }

    @Test
    void aRefusedPolicyNameLeavesEveryTargetUnchanged() {
        String table = globalTable("ras-policy", "eu-west-1");
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 3, "MaximumUnits": 9,
                 "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70}}}}
                """.formatted(table)).statusCode(200);

        // The model's pattern lets a blank name through, but Application Auto Scaling refuses it.
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s",
                 "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 4, "MaximumUnits": 12,
                   "ScalingPolicyUpdate": {"PolicyName": " ", "TargetTrackingScalingPolicyConfiguration": {"TargetValue": 60}}},
                 "ReplicaUpdates": [{"RegionName": "eu-west-1",
                   "ReplicaProvisionedReadCapacityAutoScalingUpdate": {"MinimumUnits": 1, "MaximumUnits": 2,
                     "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50}}}}]}
                """.formatted(table))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("PolicyName is required."));

        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".MinimumUnits", contains(3, 3))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".MaximumUnits", contains(9, 9))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".ScalingPolicies", contains(hasSize(1), hasSize(1)))
            .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.TargetValue", equalTo(70.0f))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedReadCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", contains(true, true));
    }

    @Test
    void anotherAccountsTableArnIsRefused() {
        String table = globalTable("ras-account", "us-east-2");
        String foreignArn = "arn:aws:dynamodb:us-east-1:111122223333:table/" + table;
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + foreignArn + "\"}")
            .statusCode(400)
            .body("__type", endsWith("AccessDeniedException"));
        // A complete update, since one is checked before the table is looked up.
        ddb("UpdateTableReplicaAutoScaling", update(foreignArn, write("1", "2", POLICY.formatted("50"))))
            .statusCode(400)
            .body("__type", endsWith("AccessDeniedException"));

        // The caller's own table of that name is untouched.
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", contains(true, true));
    }

    @Test
    void theModelsConstraintsAreReportedTogether() {
        String table = globalTable("ras-model", "us-east-2");
        ddb("UpdateTableReplicaAutoScaling", """
                {
                  "TableName": "%s",
                  "ProvisionedWriteCapacityAutoScalingUpdate": {
                    "MinimumUnits": 0, "MaximumUnits": 5,
                    "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {}}
                  },
                  "ReplicaUpdates": [{}]
                }""".formatted(table))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", containsString("3 validation errors detected"))
            .body("message", containsString("Value '0' at 'provisionedWriteCapacityAutoScalingUpdate.minimumUnits'"
                    + " failed to satisfy constraint: Member must have value greater than or equal to 1"))
            .body("message", containsString("'provisionedWriteCapacityAutoScalingUpdate.scalingPolicyUpdate"
                    + ".targetTrackingScalingPolicyConfiguration.targetValue' failed to satisfy constraint:"
                    + " Member must not be null"))
            .body("message", containsString("'replicaUpdates.1.member.regionName' failed to satisfy constraint:"
                    + " Member must not be null"));
    }

    @Test
    void anUnknownTableIsNotFound() {
        // Existence is checked after the semantic checks (AWS, measured), so the update carries a complete body.
        String complete = "{\"TableName\": \"ras-missing-table\", \"ProvisionedWriteCapacityAutoScalingUpdate\": "
                + "{\"MinimumUnits\": 1, \"MaximumUnits\": 2, \"ScalingPolicyUpdate\": "
                + "{\"TargetTrackingScalingPolicyConfiguration\": {\"TargetValue\": 50}}}}";
        for (String action : new String[] {"DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling"}) {
            ddb(action, "UpdateTableReplicaAutoScaling".equals(action) ? complete : "{\"TableName\": \"ras-missing-table\"}")
                .statusCode(400)
                .body("__type", endsWith("ResourceNotFoundException"));
        }
        ddb("DescribeTableReplicaAutoScaling", "{}")
            .statusCode(400)
            .body("message", equalTo("The parameter 'TableName' is required but was not present in the request"));
    }

    @Test
    void aTableThatIsNotGlobalDoesNotExistToBothOperations() {
        String table = name("ras-aws-plain");
        createTable(table);
        for (String action : new String[] {"DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling"}) {
            String body = "UpdateTableReplicaAutoScaling".equals(action)
                    ? update(table, write("1", "5", POLICY.formatted("50"))) : "{\"TableName\": \"" + table + "\"}";
            notFound(ddb(action, body), table);
        }
        // Once it has a replica it is one.
        makeGlobal(table, "eu-west-1");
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
        String table = globalTable("ras-aws-model", "eu-west-1");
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
        String table = globalTable("ras-aws-three", "eu-west-1");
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
        String table = globalTable("ras-aws-bounds", "eu-west-1");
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
        // The edges are accepted.
        for (String value : new String[] {"10", "90"}) {
            ddb("UpdateTableReplicaAutoScaling", update(table, write("2147483647", "2147483647",
                    POLICY.formatted(value)))).statusCode(200);
        }
    }

    @Test
    void whatAwsAcceptsIsAccepted() {
        String table = globalTable("ras-aws-lenient", "eu-west-1");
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
        String table = globalTable("ras-aws-refused", "eu-west-1");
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
        String table = globalTable("ras-aws-atomic", "eu-west-1");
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
        String table = globalTable("ras-aws-policy", "eu-west-1");
        String named = "\"ScalingPolicyUpdate\": {\"PolicyName\": \"mine\", \"TargetTrackingScalingPolicyConfiguration\": "
                + "{\"TargetValue\": 60}}";
        String path = "TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                + ".ScalingPolicies.PolicyName";
        ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", named))).statusCode(200)
            .body(path, contains("mine"));
        ddb("UpdateTableReplicaAutoScaling", update(table, write("1", "5", POLICY.formatted("50")))).statusCode(200)
            .body(path, contains("DynamoDBWriteCapacityUtilization:table/" + table));
    }

    /** A provisioned table with a global secondary index, made a global table with one more replica. */
    private static String globalTable(String prefix, String replicaRegion) {
        String table = name(prefix);
        createTable(table);
        ddb("UpdateTable", """
                {"TableName": "%s", "ReplicaUpdates": [{"Create": {"RegionName": "%s"}}]}
                """.formatted(table, replicaRegion)).statusCode(200);
        return table;
    }

    private static void createTable(String table) {
        ddb("CreateTable", """
                {
                  "TableName": "%s",
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"},
                                           {"AttributeName": "v", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5},
                  "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"},
                  "GlobalSecondaryIndexes": [{
                    "IndexName": "byV",
                    "KeySchema": [{"AttributeName": "v", "KeyType": "HASH"}],
                    "Projection": {"ProjectionType": "ALL"},
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}
                  }]
                }""".formatted(table)).statusCode(200);
    }

    private static String name(String prefix) {
        return prefix + "-" + Long.toString(System.nanoTime(), 36);
    }

    private static ValidatableResponse autoScaling(String region, String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260101/" + region
                        + "/application-autoscaling/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", "AnyScaleFrontendService." + action)
                .body(body)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    private static final String POLICY =
            "\"ScalingPolicyUpdate\": {\"TargetTrackingScalingPolicyConfiguration\": {\"TargetValue\": %s}}";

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

    private static void makeGlobal(String table, String replicaRegion) {
        ddb("UpdateTable", """
                {"TableName": "%s", "ReplicaUpdates": [{"Create": {"RegionName": "%s"}}]}
                """.formatted(table, replicaRegion)).statusCode(200);
    }
}
