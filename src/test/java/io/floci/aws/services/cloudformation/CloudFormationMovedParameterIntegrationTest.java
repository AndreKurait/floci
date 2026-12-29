package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.CfnStackWaits.FAILING_RESOURCE_REASON;
import static io.floci.aws.testing.CfnStackWaits.failedResourceReason;
import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * An update, and the rollback of one, whose previous template reads a parameter that is there still, with another
 * value. The update sends the value it has now, as "CloudFormation uses the latest version of the parameter whenever
 * you create or update the stack"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/dynamic-references-ssm.html). The rollback puts
 * back what the stack kept of its last deployment, which AWS documents nothing of beside that a rollback goes back to
 * the "last known stable state" (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
 * It replaces or deletes no resource for the parameter alone. What it does to a table is in
 * {@link CloudFormationMovedTableParameterIntegrationTest}.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationMovedParameterIntegrationTest extends CloudFormationMovedParameterFixture {

    @InjectSpy
    CfnResourceDispatcher dispatcher;

    /** The template is as it was. The zone, which an instance keeps, is no reason to replace it. */
    @Test
    void anUpdateSendsWhatMovedToTheDatabaseThatIsThere() {
        put("zone", "us-east-1a");
        put("retention", "7");
        String template = """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "AvailabilityZone": "%s", "BackupRetentionPeriod": "%s"}}%%s
                }, "Outputs": {"Db": {"Value": {"Ref": "Db"}}}}"""
                .formatted(reference("zone"), reference("retention"));
        Stack created = stack.create(template.formatted(""));
        String database = instance(output(created, "Db")).dbiResourceId();
        put("zone", "us-east-1b");
        put("retention", "9");

        stack.update(template.formatted(""), "UPDATE_COMPLETE");

        assertInstance(created, database, "us-east-1a", 9);

        put("retention", "12");
        stack.update(template.formatted(failingResourceAfter("Db")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
        assertInstance(created, database, "us-east-1a", 9);
        assertEquals("9", keptValues().get(reference("retention")));
    }

    /** After the parameter moved, the previous template names a zone that the instance was never in. */
    @Test
    void anUpdateToTheZoneTheDatabaseIsInKeepsIt() {
        put("zone", "us-east-1a");
        Stack created = stack.create(zoned(reference("zone"), 7, ""));
        String database = instance(output(created, "Db")).dbiResourceId();
        put("zone", "us-east-1b");
        stack.update(zoned(reference("zone"), 8, ""), "UPDATE_COMPLETE");
        assertInstance(created, database, "us-east-1a", 8);

        Stack updated = stack.update(zoned("us-east-1a", 9, ""), "UPDATE_COMPLETE");

        assertEquals(output(created, "Db"), output(updated, "Db"));
        assertInstance(updated, database, "us-east-1a", 9);

        Stack replaced = stack.update(zoned("us-east-1b", 9, ""), "UPDATE_COMPLETE");
        assertNotEquals(output(created, "Db"), output(replaced, "Db"));
        assertEquals("us-east-1b", instance(output(replaced, "Db")).availabilityZone());
    }

    /** The stack kept the zone that the parameter moved to, which the database it goes back to was never in. */
    @Test
    void rollbackStackKeepsADatabaseThatIsInAnotherZoneThanTheParameterNamed() {
        put("zone", "us-east-1a");
        Stack created = stack.create(zoned(reference("zone"), 7, ""));
        String database = instance(output(created, "Db")).dbiResourceId();
        put("zone", "us-east-1b");
        stack.update(zoned(reference("zone"), 8, ""), "UPDATE_COMPLETE");
        assertEquals("us-east-1b", keptValues().get(reference("zone")));
        stack.updateWithoutRollback(zoned("us-east-1a", 9, failingResourceAfter("Db")), "UPDATE_FAILED");
        assertInstance(created, database, "us-east-1a", 9);

        stack.rollBack();

        assertInstance(created, database, "us-east-1a", 8);
    }

    private static String zoned(String zone, int retention, String more) {
        return """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "AvailabilityZone": "%s", "BackupRetentionPeriod": %d}}%s
                }, "Outputs": {"Db": {"Value": {"Ref": "Db"}}}}""".formatted(zone, retention, more);
    }

    private void assertInstance(Stack created, String resourceId, String zone, int retention) {
        DBInstance held = instance(output(created, "Db"));
        assertEquals(List.of(resourceId, zone, retention),
                List.of(held.dbiResourceId(), held.availabilityZone(), held.backupRetentionPeriod()));
    }

    /** Of types whose previous properties are written again. The next update has the new values, as ever. */
    @Test
    void aRollbackWritesTheValuesOfThePreviousDeploymentAgain() {
        put("display", "then");
        put("threshold", "5");
        String template = notifications(reference("display"), reference("threshold"));
        Stack created = stack.create(template.formatted(""));
        put("display", "now");
        put("threshold", "9");

        stack.update(template.formatted(failingResourceAfter("Alarm")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
        assertNotifications(created, "then", 5);
        assertEquals(Map.of(reference("display"), "then", reference("threshold"), "5"), keptValues());

        stack.update(template.formatted(""), "UPDATE_COMPLETE");

        assertNotifications(created, "now", 9);
    }

    @Test
    void aContinuedRollbackHasTheValuesOfTheFirst() {
        put("threshold", "5");
        String template = notifications("then", reference("threshold"));
        Stack created = stack.create(template.formatted(""));
        put("threshold", "9");
        AtomicBoolean refused = new AtomicBoolean();
        doAnswer(call -> {
            if (refused.compareAndSet(false, true)) {
                throw new IllegalStateException("the first rollback is refused");
            }
            return call.callRealMethod();
        }).when(dispatcher).provisionPreviousProperties(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any());

        stack.update(template.formatted(failingResourceAfter("Alarm")), "UPDATE_ROLLBACK_FAILED");
        assertTrue(refused.get());
        assertNotifications(created, "then", 9);
        put("threshold", "12");

        cloudFormation().continueUpdateRollback(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation(), stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        assertNotifications(created, "then", 5);
    }

    /** What a stack of an older Floci has: nothing says what the alarm had, so it stays, and the stack says so. */
    @Test
    void aStackThatKeptNoValuesDoesNotPutTheResourceBack() {
        put("threshold", "5");
        String template = notifications("then", reference("threshold"));
        Stack created = stack.create(template.formatted(""));
        cloudFormationService.describeStacks(stack.name(), REGION).getFirst().replaceSsmReferenceValues(Map.of());
        put("threshold", "9");

        assertNotPutBack(created, template, "ssm");
    }

    /** The stack keeps a digest of a secret, which tells whether the rollback still reads what the alarm had. */
    @Test
    void aResourceWithTheValueOfASecretIsPutBackUntilTheSecretMoves() {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        String secret = stack.name() + "-secret";
        secrets.createSecret(request -> request.name(secret).secretString("5"));
        try {
            String template = notifications("then", "{{resolve:secretsmanager:" + secret + ":SecretString}}");
            Stack created = stack.create(template.formatted(""));
            stack.update(template.replace("\"Sum\"", "\"Maximum\"").formatted(failingResourceAfter("Alarm")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Statistic.SUM, alarm(created).statistic());
            assertNotifications(created, "then", 5);
            secrets.putSecretValue(request -> request.secretId(secret).secretString("9"));

            assertNotPutBack(created, template, "secretsmanager");
        } finally {
            secrets.deleteSecret(request -> request.secretId(secret).forceDeleteWithoutRecovery(true));
        }
    }

    private void assertNotPutBack(Stack created, String template, String kind) {
        stack.update(template.formatted(failingResourceAfter("Alarm")), "UPDATE_ROLLBACK_FAILED");

        assertEquals("Not rolled back: Threshold reads a dynamic reference (" + kind + ") and no longer resolves to "
                + "the value it was last written with.", cloudFormation().describeStackResource(
                        request -> request.stackName(stack.name()).logicalResourceId("Alarm"))
                .stackResourceDetail().resourceStatusReason());
        assertNotifications(created, "then", 9);
        assertEquals(Map.of(), keptValues());
    }

    /** Of types that keep a record of their own, which takes from the previous template what that declares. */
    @Test
    void aDatabaseGoesBackToWhatThePreviousTemplateSaidThen() {
        put("retention", "7");
        String template = """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "BackupRetentionPeriod": "%1$s"}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DependsOn": "Db", "Properties": {
                    "Engine": "aurora-postgresql", "MasterUsername": "dbadmin", "MasterUserPassword": "password123",
                    "BackupRetentionPeriod": "%1$s"}}%2$s
                }, "Outputs": {"Db": {"Value": {"Ref": "Db"}}, "Cluster": {"Value": {"Ref": "Cluster"}}}}""";
        Stack created = stack.create(template.formatted(reference("retention"), ""));
        put("retention", "9");

        stack.update(template.formatted("12", failingResourceAfter("Cluster")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
        RdsClient rds = stack.client(RdsClient.builder());
        assertEquals(List.of(7, 7), List.of(instance(output(created, "Db")).backupRetentionPeriod(),
                rds.describeDBClusters(request -> request.dbClusterIdentifier(output(created, "Cluster"))).dbClusters()
                        .getFirst().backupRetentionPeriod()));
    }

    /**
     * An update that was not rolled back got through the topic and what the database changed. RollbackStack goes back
     * to the values of then with both sides, so the database is not made anew for its zone.
     */
    @Test
    void rollbackStackReplacesNoDatabaseForAParameterThatMoved() {
        Map<String, String> before = Map.of("zone", "us-east-1a", "retention", "7", "display", "then");
        before.forEach(this::put);
        String template = """
                {"Resources": {
                  "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"DisplayName": "%s"}},
                  "Db": {"Type": "AWS::RDS::DBInstance", "DependsOn": "Topic", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "password123", "AvailabilityZone": "%s", "BackupRetentionPeriod": "%s"}}%s
                }, "Outputs": {"Topic": {"Value": {"Ref": "Topic"}}, "Db": {"Value": {"Ref": "Db"}}}}""";
        Stack created = stack.create(template.formatted(reference("display"), reference("zone"),
                reference("retention"), ""));
        String database = instance(output(created, "Db")).dbiResourceId();
        Map.of("zone", "us-east-1b", "retention", "9", "display", "now").forEach(this::put);

        stack.updateWithoutRollback(template.formatted(reference("display"), reference("zone"), "12",
                failingResourceAfter("Db")), "UPDATE_FAILED");
        assertEquals("now", displayName(created));
        assertInstance(created, database, "us-east-1a", 12);

        stack.rollBack();

        assertInstance(created, database, "us-east-1a", 7);
        assertEquals("then", displayName(created));
        assertEquals(byReference(before), keptValues());
    }

    /** As above, for a type that makes the resource anew when a create-only property changed. */
    @Test
    void rollbackStackKeepsAServiceWhoseSchedulingMoved() {
        put("strategy", "REPLICA");
        String template = """
                {"Resources": {
                  "Cluster": {"Type": "AWS::ECS::Cluster"},
                  "Task": {"Type": "AWS::ECS::TaskDefinition", "Properties": {"ContainerDefinitions": [
                    {"Name": "web", "Image": "nginx", "Memory": 128}]}},
                  "Service": {"Type": "AWS::ECS::Service", "Properties": {"Cluster": {"Ref": "Cluster"},
                    "TaskDefinition": {"Ref": "Task"}, "DesiredCount": 0, "SchedulingStrategy": "%1$s"}},
                  "Strategy": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%1$s"}}
                }}""".formatted(reference("strategy"));
        stack.create(template);
        String service = physicalId("Service");
        put("strategy", "DAEMON");

        stack.updateWithoutRollback(template, "UPDATE_FAILED");
        assertThat(failedResourceReason(stack.name()), containsString("Replacement type updates not supported"));
        assertEquals("DAEMON", stored(physicalId("Strategy")));
        stack.rollBack();

        assertEquals(service, physicalId("Service"));
        assertEquals("REPLICA", stored(physicalId("Strategy")));
    }

    private static String notifications(String displayName, String threshold) {
        return """
                {"Resources": {
                  "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"DisplayName": "%s"}},
                  "Alarm": {"Type": "AWS::CloudWatch::Alarm", "Properties": {"AlarmActions": [{"Ref": "Topic"}],
                    "Namespace": "Moved", "MetricName": "Count", "Statistic": "Sum", "Period": 60,
                    "EvaluationPeriods": 1, "ComparisonOperator": "GreaterThanThreshold", "Threshold": "%s"}}%%s
                }, "Outputs": {"Topic": {"Value": {"Ref": "Topic"}}, "Alarm": {"Value": {"Ref": "Alarm"}}}}"""
                .formatted(displayName, threshold);
    }

    private void assertNotifications(Stack created, String displayName, double threshold) {
        assertEquals(List.of(displayName, threshold), List.of(displayName(created), alarm(created).threshold()));
    }

    private MetricAlarm alarm(Stack created) {
        return stack.client(CloudWatchClient.builder()).describeAlarms(request -> request
                .alarmNames(output(created, "Alarm"))).metricAlarms().getFirst();
    }

    private DBInstance instance(String id) {
        return stack.client(RdsClient.builder()).describeDBInstances(request -> request.dbInstanceIdentifier(id))
                .dbInstances().getFirst();
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }
}
