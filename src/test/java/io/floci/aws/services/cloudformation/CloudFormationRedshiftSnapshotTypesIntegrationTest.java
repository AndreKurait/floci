package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.ScheduledAction;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** A cluster's snapshot, the grant and the schedule of such, and what pauses a cluster follow their stack. */
@QuarkusTest
class CloudFormationRedshiftSnapshotTypesIntegrationTest {

    private static final String ACCOUNT = "417263958032";
    private static final String ARN = "arn:aws:redshift:us-east-1:" + ACCOUNT + ":";

    @InjectMock
    RedshiftContainerManager containers;
    @InjectMock
    RedshiftProxyManager proxies;
    @Inject
    RedshiftService redshift;
    @Inject
    RedshiftScheduledActionService actions;

    @BeforeEach
    void clustersRunNowhere() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any())).thenAnswer(call ->
                    new RedshiftContainerHandle("container", call.getArgument(1), "localhost", 5432));
            doAnswer(call -> Files.writeString(call.getArgument(3, Path.class), "SELECT 1;")).when(mock)
                    .takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
        });
    }

    @Test
    void theyFollowTheTemplateAndAFailedUpdateIsUndone() {
        String name = "rs-types-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, name, template(name, 5, "Pause", true, ""),
                        "CREATE_COMPLETE");
                assertEquals(ARN + "snapshotcopygrant:" + name, output(created, "Grant"));
                assertEquals(ARN + "snapshotschedule:" + name, output(created, "Schedule"));
                assertEquals(ARN + "snapshot:" + name + "/" + name, output(created, "Snapshot"));
                assertEquals(name, output(created, "Action"));
                assertEquals("ACTIVE", output(created, "State"));
                assertEquals("available,manual," + ACCOUNT, output(created, "Taken"));
                assertHeld(name, 5, ScheduledAction.PAUSE_CLUSTER, true);

                CfnStackWaits.updateStack(cfn, name, template(name, 9, "Resume", false,
                        failingResourceAfter("Action")), "UPDATE_ROLLBACK_COMPLETE");
                assertHeld(name, 5, ScheduledAction.PAUSE_CLUSTER, true);

                Stack updated = CfnStackWaits.updateStack(cfn, name, template(name, 9, "Resume", false, ""),
                        "UPDATE_COMPLETE");
                assertEquals("DISABLED", output(updated, "State"));
                assertEquals(output(created, "Snapshot"), output(updated, "Snapshot"));
                assertHeld(name, 9, ScheduledAction.RESUME_CLUSTER, false);
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
        RequestScopes.runAs(ACCOUNT, Region.US_EAST_1.id(), () -> {
            assertEquals(List.of(), redshift.describeSnapshots(null, name));
            assertTrue(redshift.storedTags(ARN + "snapshotcopygrant:" + name).isEmpty());
            assertTrue(redshift.storedTags(ARN + "snapshotschedule:" + name).isEmpty());
        });
    }

    @Test
    void aClusterIsNotResizedOnASchedule() {
        String name = "rs-resize-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            try {
                CfnStackWaits.createStack(cfn, name, """
                        {"Resources": {"Action": {"Type": "AWS::Redshift::ScheduledAction", "Properties": {
                          "ScheduledActionName": "%s", "IamRole": "arn:aws:iam::%s:role/scheduler",
                          "Schedule": "cron(0 12 * * ? *)",
                          "TargetAction": {"ResizeCluster": {"ClusterIdentifier": "any", "NumberOfNodes": 4}}}}}}"""
                        .formatted(name, ACCOUNT), "ROLLBACK_COMPLETE");
                assertTrue(cfn.describeStackEvents(events -> events.stackName(name)).stackEvents().stream()
                        .anyMatch(event -> String.valueOf(event.resourceStatusReason())
                                .contains("Scheduled ResizeCluster actions are not supported.")));
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    private void assertHeld(String name, int number, String target, boolean enabled) {
        Map<String, String> tags = Map.of("number", String.valueOf(number));
        RequestScopes.runAs(ACCOUNT, Region.US_EAST_1.id(), () -> {
            Snapshot snapshot = redshift.describeSnapshots(name, null).getFirst();
            assertEquals(number, snapshot.getManualSnapshotRetentionPeriod());
            assertEquals(tags, redshift.storedTags(snapshot.getSnapshotArn()));
            assertEquals(tags, redshift.storedTags(ARN + "snapshotcopygrant:" + name));
            assertEquals(tags, redshift.storedTags(ARN + "snapshotschedule:" + name));
            assertEquals(List.of("rate(" + number + " hours)"), redshift.describeSnapshotSchedules(name, null, null,
                    null, null, null).items().getFirst().getScheduleDefinitions());
            ScheduledAction action = actions.getScheduledAction(name);
            assertEquals(target, action.getTargetActionType());
            assertEquals(enabled, action.isEnabled());
            assertEquals("cron(0 " + number + " * * ? *)", action.getSchedule());
            assertEquals("at " + number, action.getDescription());
        });
    }

    private static String template(String name, int number, String verb, boolean enable, String more) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::Redshift::Cluster", "Properties": {"ClusterIdentifier": "%1$s",
                    "NodeType": "ra3.large", "DBName": "dev", "ClusterType": "single-node", "MasterUsername": "admin",
                    "MasterUserPassword": "Original123"}},
                  "Grant": {"Type": "AWS::Redshift::SnapshotCopyGrant", "Properties": {
                    "SnapshotCopyGrantName": "%1$s", "Tags": [{"Key": "number", "Value": "%2$d"}]}},
                  "Schedule": {"Type": "AWS::Redshift::SnapshotSchedule", "Properties": {
                    "ScheduleIdentifier": "%1$s", "ScheduleDefinitions": ["rate(%2$d hours)"],
                    "Tags": [{"Key": "number", "Value": "%2$d"}]}},
                  "Snapshot": {"Type": "AWS::Redshift::Snapshot", "Properties": {
                    "SnapshotIdentifier": "%1$s", "ClusterIdentifier": {"Ref": "Cluster"},
                    "ManualSnapshotRetentionPeriod": %2$d, "Tags": [{"Key": "number", "Value": "%2$d"}]}},
                  "Action": {"Type": "AWS::Redshift::ScheduledAction", "DependsOn": ["Grant", "Schedule", "Snapshot"],
                    "Properties": {"ScheduledActionName": "%1$s", "IamRole": "arn:aws:iam::%5$s:role/scheduler",
                      "Schedule": "cron(0 %2$d * * ? *)", "ScheduledActionDescription": "at %2$d", "Enable": %4$s,
                      "TargetAction": {"%3$sCluster": {"ClusterIdentifier": {"Ref": "Cluster"}}}}}%6$s},
                 "Outputs": {
                  "Grant": {"Value": {"Ref": "Grant"}}, "Schedule": {"Value": {"Ref": "Schedule"}},
                  "Snapshot": {"Value": {"Ref": "Snapshot"}}, "Action": {"Value": {"Ref": "Action"}},
                  "State": {"Value": {"Fn::GetAtt": ["Action", "State"]}},
                  "Taken": {"Value": {"Fn::Sub":
                    "${Snapshot.Status},${Snapshot.SnapshotType},${Snapshot.OwnerAccount}"}}}}"""
                .formatted(name, number, verb, enable, ACCOUNT, more);
    }
}
