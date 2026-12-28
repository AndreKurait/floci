package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.Tag;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A stack's ResourceAction acts on an update of the cluster, once its value differs from the previous template's:
 * pause-cluster pauses it, resume-cluster brings back the cluster the previous template paused, a failover changes
 * nothing, and a create or an update that leaves the value as it was does none of it.
 */
@QuarkusTest
class RedshiftClusterResourceActionCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("rs-action-cfn-it");

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    private final String cluster = "rs-action-" + Long.toString(System.nanoTime(), 36);

    @BeforeEach
    void prepareRuntime() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenAnswer(invocation -> new RedshiftContainerHandle("mock-container",
                            invocation.getArgument(1), "localhost", 5432));
            when(mock.resume(anyString(), anyString(), anyString(), anyString()))
                    .thenAnswer(invocation -> new RedshiftContainerHandle("mock-container",
                            invocation.getArgument(1), "localhost", 5432));
        });
    }

    // Catches: a ResourceAction a stack gives that is accepted and ignored, leaving the cluster available.
    @Test
    void anUpdateThatAsksToPauseThenResumeMovesTheClusterThroughPausedAndBack() {
        stack.create(template(null, "blue"));
        assertEquals("available", described().clusterStatus());

        stack.update(template("pause-cluster", "blue"), "UPDATE_COMPLETE");
        assertEquals("paused", described().clusterStatus());

        stack.update(template("resume-cluster", "green"), "UPDATE_COMPLETE");
        assertEquals("available", described().clusterStatus());
        assertEquals(List.of("green"), tagValues());
    }

    // Catches: a new cluster paused by the create, which is not among the calls AWS lists for a create.
    @Test
    void aCreateThatGivesAResourceActionLeavesTheClusterAvailable() {
        stack.create(template("pause-cluster", "blue"));

        assertEquals("available", described().clusterStatus());
    }

    // Catches: a pause-cluster that stays in the template pausing again a cluster someone resumed meanwhile, on an
    // update that changes only a tag.
    @Test
    void anUpdateThatKeepsPauseClusterLeavesAClusterResumedMeanwhileRunning() {
        stack.create(template(null, "blue"));
        stack.update(template("pause-cluster", "blue"), "UPDATE_COMPLETE");
        redshift().resumeCluster(request -> request.clusterIdentifier(cluster));
        assertEquals("available", described().clusterStatus());

        stack.update(template("pause-cluster", "green"), "UPDATE_COMPLETE");

        assertEquals("available", described().clusterStatus());
        assertEquals(List.of("green"), tagValues());
    }

    // Catches: a resume-cluster that stays in the template resuming a cluster that runs, which fails every later
    // update of the stack.
    @Test
    void aResumeClusterLeftInTheTemplateDoesNotFailTheNextUpdates() {
        stack.create(template(null, "blue"));
        stack.update(template("pause-cluster", "blue"), "UPDATE_COMPLETE");
        stack.update(template("resume-cluster", "blue"), "UPDATE_COMPLETE");

        stack.update(template("resume-cluster", "green"), "UPDATE_COMPLETE");
        stack.update(template("resume-cluster", "red"), "UPDATE_COMPLETE");

        assertEquals("available", described().clusterStatus());
        assertEquals(List.of("red"), tagValues());
    }

    // Catches: a resume-cluster of a template whose predecessor did not say pause-cluster failing the update, as
    // ResumeCluster refuses a cluster that is not paused.
    @Test
    void aResumeClusterWhereThePreviousTemplateDidNotPauseLeavesTheClusterAlone() {
        stack.create(template(null, "blue"));

        stack.update(template("resume-cluster", "green"), "UPDATE_COMPLETE");

        assertEquals("available", described().clusterStatus());
    }

    // Catches: a failover failing the update, which the update handler of AWS never does: it takes the step only for
    // a template that sets MultiAZ, and Floci keeps no second compute to fail over to.
    @Test
    void aFailoverLeavesTheUpdateCompleteAndTheClusterAvailable() {
        stack.create(template(null, "blue"));
        stack.update(template("failover-primary-compute", "green"), "UPDATE_COMPLETE");
        assertEquals("available", described().clusterStatus());
    }

    @Test
    void aFailoverOfAMultiAzTemplateLeavesTheUpdateCompleteAndTheClusterAvailable() {
        stack.create(template(null, "blue", true, ""));
        stack.update(template("failover-primary-compute", "blue", true, ""), "UPDATE_COMPLETE");
        assertEquals("available", described().clusterStatus());
    }

    // What a later failure leaves of an update that paused the cluster: a cluster's update is not replayed, so the
    // stack's rollback cannot be completed and the cluster stays as the update left it.
    @Test
    void aLaterFailureAfterAPauseLeavesTheClusterPausedAndTheRollbackUnimplemented() {
        stack.create(template(null, "blue"));

        stack.update(template("pause-cluster", "green", false, CfnStackWaits.failingResourceAfter("Warehouse")),
                "UPDATE_ROLLBACK_FAILED");

        assertEquals("paused", described().clusterStatus());
    }

    // The same for an update that resumed it.
    @Test
    void aLaterFailureAfterAResumeLeavesTheClusterRunningAndTheRollbackUnimplemented() {
        stack.create(template(null, "blue"));
        stack.update(template("pause-cluster", "blue"), "UPDATE_COMPLETE");

        stack.update(template("resume-cluster", "green", false, CfnStackWaits.failingResourceAfter("Warehouse")),
                "UPDATE_ROLLBACK_FAILED");

        assertEquals("available", described().clusterStatus());
    }

    private RedshiftClient redshift() {
        return stack.client(RedshiftClient.builder());
    }

    private Cluster described() {
        return redshift().describeClusters(request -> request.clusterIdentifier(cluster)).clusters().getFirst();
    }

    /** The values of the tags of the cluster but for those CloudFormation gives it. */
    private List<String> tagValues() {
        return described().tags().stream().filter(tag -> !tag.key().startsWith("aws:")).map(Tag::value).toList();
    }

    private String template(String resourceAction, String env) {
        return template(resourceAction, env, false, "");
    }

    private String template(String resourceAction, String env, boolean multiAz, String failing) {
        String action = resourceAction == null ? "" : "\"ResourceAction\":\"" + resourceAction + "\",";
        String zones = multiAz ? "\"MultiAZ\":true," : "";
        return """
                {"Resources":{"Warehouse":{"Type":"AWS::Redshift::Cluster","Properties":{
                  "ClusterIdentifier":"%s","NodeType":"ra3.large","DBName":"dev",
                  %s%s"Tags":[{"Key":"env","Value":"%s"}],
                  "MasterUsername":"admin","MasterUserPassword":"Original123"}}%s}}
                """.formatted(cluster, action, zones, env, failing);
    }
}
