package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBCluster;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@code PerformanceInsightsKmsKeyId} of {@code AWS::RDS::DBCluster}, read back through
 * {@code DescribeDBClusters} as the key's ARN: a created cluster has it, an update changes it in
 * place, a template that leaves it out leaves it as it is, a key the account cannot use rolls the
 * update back, and a failed update puts back the key the previous template declared.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsClusterInsightsKeyIntegrationTest {

    private static final String KEY_A = "{\"Fn::GetAtt\": [\"KeyA\", \"Arn\"]}";

    private static final String KEY_B = "{\"Fn::GetAtt\": [\"KeyB\", \"Arn\"]}";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-cluster-insights-key");

    @Test
    void aClusterTakesItsPerformanceInsightsKeyFromTheTemplateAndFollowsItInPlace() {
        Stack created = stack.create(template(insights(KEY_A), false));
        String clusterId = output(created, "ClusterId");
        assertEquals(output(created, "KeyAArn"), describe(clusterId).performanceInsightsKMSKeyId());

        Stack changed = stack.update(template(insights(KEY_B), false), "UPDATE_COMPLETE");

        assertEquals(clusterId, output(changed, "ClusterId"));
        assertEquals(output(changed, "KeyBArn"), describe(clusterId).performanceInsightsKMSKeyId());
    }

    @Test
    void aTemplateThatLeavesTheInsightsKeyOutLeavesItAsItIs() {
        Stack created = stack.create(template(insights(KEY_A), false));
        String clusterId = output(created, "ClusterId");

        stack.update(template("", false), "UPDATE_COMPLETE");

        assertEquals(output(created, "KeyAArn"), describe(clusterId).performanceInsightsKMSKeyId());
    }

    @Test
    void aFailedUpdatePutsBackTheInsightsKeyThePreviousTemplateDeclared() {
        Stack created = stack.create(template(insights(KEY_A), false));
        String clusterId = output(created, "ClusterId");

        // The cluster takes the new key, then a later resource fails, so the stack rolls back.
        stack.update(template(insights(KEY_B), true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(output(created, "KeyAArn"), describe(clusterId).performanceInsightsKMSKeyId());
    }

    @Test
    void anUpdateWithAKeyTheAccountCannotUseRollsBackAndChangesNothing() {
        Stack created = stack.create(template(insights(KEY_A), false));
        String clusterId = output(created, "ClusterId");

        stack.update(template(insights("\"alias/no-such-key\""), false), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(output(created, "KeyAArn"), describe(clusterId).performanceInsightsKMSKeyId());
    }

    /** Performance Insights on, with the key given as JSON. */
    private static String insights(String key) {
        return ", \"PerformanceInsightsEnabled\": true, \"PerformanceInsightsKmsKeyId\": " + key;
    }

    /** The cluster with the {@code properties} given, and a resource that fails after it when {@code laterFails}. */
    private static String template(String properties, boolean laterFails) {
        return """
                {"Resources": {
                  "KeyA": {"Type": "AWS::KMS::Key", "Properties": {}},
                  "KeyB": {"Type": "AWS::KMS::Key", "Properties": {}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                    "MasterUsername": "dbadmin", "MasterUserPassword": "password123"%s}}%s
                }, "Outputs": {
                  "ClusterId": {"Value": {"Ref": "Cluster"}},
                  "KeyAArn": {"Value": {"Fn::GetAtt": ["KeyA", "Arn"]}},
                  "KeyBArn": {"Value": {"Fn::GetAtt": ["KeyB", "Arn"]}}
                }}
                """.formatted(properties, laterFails ? CfnStackWaits.failingResourceAfter("Cluster") : "");
    }

    private DBCluster describe(String clusterId) {
        RdsClient rds = stack.client(RdsClient.builder());
        return rds.describeDBClusters(request -> request.dbClusterIdentifier(clusterId)).dbClusters().getFirst();
    }
}
