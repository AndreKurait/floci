package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.Tag;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The step a stack's ResourceAction takes on a cluster needs what the same request needs when it is made directly:
 * PauseCluster, ResumeCluster or FailoverPrimaryCompute on the cluster itself, whichever of the three the value names,
 * and none of the others' right stands in for it. It is asked before the update changes anything, and a value the
 * update leaves as it was asks for nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftClusterResourceActionIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PAUSE = "redshift:PauseCluster";
    private static final String RESUME = "redshift:ResumeCluster";
    private static final String FAILOVER = "redshift:FailoverPrimaryCompute";
    private static final String CHANGES = allow("redshift:ModifyCluster", "redshift:CreateTags", "redshift:DeleteTags");

    @InjectMock
    RedshiftContainerManager containers;
    @InjectMock
    RedshiftProxyManager proxies;

    private final String cluster = "wh-" + suffix;
    private final String arn = "arn:aws:redshift:us-east-1:" + account + ":cluster:" + cluster;

    @BeforeEach
    void aRuntime() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any())).thenAnswer(call ->
                    new RedshiftContainerHandle("container", call.getArgument(1), "localhost", 5432));
            when(mock.resume(anyString(), anyString(), anyString(), anyString())).thenAnswer(call ->
                    new RedshiftContainerHandle("container", call.getArgument(1), "localhost", 5432));
        });
    }

    // Catches: a role that may only resume or fail over pausing the cluster, because the table row for the property
    // takes any of the three actions.
    @Test
    void aPauseIsRefusedToWhoMayDoOnlyTheOtherTwoStepsAndTheClusterStaysAsItWas() {
        deploy("CreateStack", root, template(null, "blue", false), "CREATE_COMPLETE");

        updateRefused(withActions(RESUME, FAILOVER), template("pause-cluster", "green", false), PAUSE);
        assertUntouched("available", "blue");

        updateRefused(caller(STACKS_ONLY, CHANGES, statement("Allow", RESUME, arn),
                statement("Allow", PAUSE, arn.replace(cluster, "other"))),
                template("pause-cluster", "green", false), PAUSE);
        assertUntouched("available", "blue");

        deploy("UpdateStack", withActions(PAUSE), template("pause-cluster", "green", false), "UPDATE_COMPLETE");
        assertUntouched("paused", "green");
    }

    @Test
    void aResumeIsRefusedToWhoMayDoOnlyTheOtherTwoStepsAndTheClusterStaysAsItWas() {
        deploy("CreateStack", root, template(null, "blue", false), "CREATE_COMPLETE");
        deploy("UpdateStack", root, template("pause-cluster", "blue", false), "UPDATE_COMPLETE");
        assertUntouched("paused", "blue");

        updateRefused(withActions(PAUSE, FAILOVER), template("resume-cluster", "green", false), RESUME);
        assertUntouched("paused", "blue");

        deploy("UpdateStack", withActions(RESUME), template("resume-cluster", "green", false), "UPDATE_COMPLETE");
        assertUntouched("available", "green");
    }

    @Test
    void aFailoverIsRefusedToWhoMayDoOnlyTheOtherTwoStepsAndTheClusterStaysAsItWas() {
        deploy("CreateStack", root, template(null, "blue", true), "CREATE_COMPLETE");

        updateRefused(withActions(PAUSE, RESUME), template("failover-primary-compute", "green", true), FAILOVER);
        assertUntouched("available", "blue");

        deploy("UpdateStack", withActions(FAILOVER), template("failover-primary-compute", "green", true),
                "UPDATE_COMPLETE");
        assertUntouched("available", "green");
    }

    // Catches: a pause-cluster that stays in the template asked for again, and refusing the role that may only change
    // a tag, or pausing the cluster that was resumed meanwhile.
    @Test
    void aValueTheUpdateLeavesAsItWasAsksForNoStepAndTakesNone() {
        deploy("CreateStack", root, template(null, "blue", false), "CREATE_COMPLETE");
        deploy("UpdateStack", root, template("pause-cluster", "blue", false), "UPDATE_COMPLETE");
        try (RedshiftClient redshift = AwsTestClients.create(RedshiftClient.builder(), account, Region.US_EAST_1)) {
            redshift.resumeCluster(request -> request.clusterIdentifier(cluster));
        }

        deploy("UpdateStack", withActions(RESUME, FAILOVER), template("pause-cluster", "green", false),
                "UPDATE_COMPLETE");

        assertUntouched("available", "green");
    }

    private Map<String, String> withActions(String... actions) {
        return caller(STACKS_ONLY, CHANGES, allow(actions));
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertUntouched(String status, String env) {
        try (RedshiftClient redshift = AwsTestClients.create(RedshiftClient.builder(), account, Region.US_EAST_1)) {
            Cluster found = redshift.describeClusters(request -> request.clusterIdentifier(cluster)).clusters()
                    .getFirst();
            assertEquals(status, found.clusterStatus());
            assertEquals(Map.of("env", env), StackTags.besideOwn(stack, "Warehouse",
                    found.tags().stream().collect(Collectors.toMap(Tag::key, Tag::value))));
        }
    }

    private String template(String resourceAction, String env, boolean multiAz) {
        String action = resourceAction == null ? "" : "\"ResourceAction\":\"" + resourceAction + "\",";
        String zones = multiAz ? "\"MultiAZ\":true," : "";
        return """
                {"Resources":{"Warehouse":{"Type":"AWS::Redshift::Cluster","Properties":{
                  "ClusterIdentifier":"%s","NodeType":"ra3.large","DBName":"dev",
                  %s%s"Tags":[{"Key":"env","Value":"%s"}],
                  "MasterUsername":"admin","MasterUserPassword":"Original123"}}}}
                """.formatted(cluster, action, zones, env);
    }
}
