package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** A stack makes, changes and deletes a cluster's snapshots and scheduled actions as its caller may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSnapshotIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TRUST_REDSHIFT = TRUST_EC2.replace("ec2.", "scheduler.redshift.");

    @InjectMock
    RedshiftContainerManager containers;
    @InjectMock
    RedshiftProxyManager proxies;

    @BeforeEach
    void aCluster() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any())).thenAnswer(call ->
                    new RedshiftContainerHandle("container", call.getArgument(1), "localhost", 5432));
            doAnswer(call -> Files.writeString(call.getArgument(3, Path.class), "SELECT 1;")).when(mock)
                    .takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
        });
        try (RedshiftClient redshift = AwsTestClients.create(RedshiftClient.builder(), account,
                Region.US_EAST_1)) {
            redshift.createCluster(cluster -> cluster.clusterIdentifier("house").nodeType("ra3.large")
                    .masterUsername("admin").masterUserPassword("Original123"));
        }
    }

    @Test
    void aSnapshotIsKeptAndDeletedOnlyByWhoMayDoItToThatOne() {
        String one = "arn:aws:redshift:us-east-1:" + account + ":snapshot:house/one";
        String other = one.replace("/one", "/other");
        String cluster = statement("Allow", "redshift:*", "arn:aws:redshift:us-east-1:" + account + ":cluster:house");
        assertCreateRefused(caller(STACKS_ONLY, cluster, statement("Allow", "redshift:*", other)), snapshot(5),
                "redshift:CreateClusterSnapshot", one);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, cluster,
                statement("Allow", "redshift:CreateClusterSnapshot", one)), snapshot(5), "CREATE_COMPLETE");
        updateRefused(caller(STACKS_ONLY, cluster, statement("Allow", "redshift:*", other)), snapshot(9),
                "redshift:ModifyClusterSnapshot");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "redshift:ModifyClusterSnapshot", one)),
                snapshot(9), "UPDATE_COMPLETE");
        deleteRefused(caller(STACKS_ONLY, cluster, statement("Allow", "redshift:*", other)),
                "redshift:DeleteClusterSnapshot");
        deleteStack(caller(STACKS_ONLY, cluster, statement("Allow", "redshift:DeleteClusterSnapshot", one)));
    }

    @Test
    void aScheduledActionPassesItsRoleAndIsNotForWhoMayOnlyPauseTheCluster() {
        String role = EnforcementFixtures.createRole(cleanup, port(), account, "/", "pauses-" + suffix, TRUST_REDSHIFT,
                NOTHING);
        String pass = statement("Allow", "iam:PassRole", role);
        assertCreateRefused(caller(STACKS_ONLY, pass, allow("redshift:PauseCluster", "redshift:ResumeCluster")),
                action(role, "Pause"), "redshift:CreateScheduledAction", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("redshift:*")), action(role, "Pause"), "iam:PassRole", role);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, pass, allow("redshift:CreateScheduledAction",
                "redshift:PauseCluster")), action(role, "Pause"), "CREATE_COMPLETE");
        updateRefused(caller(STACKS_ONLY, pass, allow("redshift:PauseCluster", "redshift:ResumeCluster")),
                action(role, "Resume"), "redshift:ModifyScheduledAction");
        updateRefused(caller(STACKS_ONLY, pass, allow("redshift:ModifyScheduledAction")), action(role, "Resume"),
                "redshift:ResumeCluster");
        deploy("UpdateStack", caller(STACKS_ONLY, pass, allow("redshift:ModifyScheduledAction",
                "redshift:ResumeCluster")), action(role, "Resume"), "UPDATE_COMPLETE");
        deleteRefused(caller(STACKS_ONLY, allow("redshift:CreateScheduledAction")), "redshift:DeleteScheduledAction");
        deleteStack(caller(STACKS_ONLY, allow("redshift:DeleteScheduledAction")));
    }

    private static String snapshot(int days) {
        return resource("AWS::Redshift::Snapshot", "\"SnapshotIdentifier\": \"one\", \"ClusterIdentifier\": \"house\","
                + " \"ManualSnapshotRetentionPeriod\": " + days);
    }

    private static String action(String role, String verb) {
        return resource("AWS::Redshift::ScheduledAction", """
                "ScheduledActionName": "nightly", "IamRole": "%s", "Schedule": "cron(0 12 * * ? *)",
                "TargetAction": {"%sCluster": {"ClusterIdentifier": "house"}}""".formatted(role, verb));
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void deleteRefused(Map<String, String> caller, String action) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }
}
