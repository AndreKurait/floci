package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ComputeEnvironmentDetail;
import software.amazon.awssdk.services.batch.model.ComputeResource;
import software.amazon.awssdk.services.batch.model.EcsSettings;
import software.amazon.awssdk.services.batch.model.EksConfiguration;
import software.amazon.awssdk.services.batch.model.UpdatePolicy;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@QuarkusTest
class CloudFormationBatchComputeEnvironmentSettingsIntegrationTest {

    private static final String CLUSTER = "arn:aws:eks:us-east-1:000000000000:cluster/batch-cluster";
    private static final String FAILING = CfnStackWaits.failingResourceAfter("Environment");

    /** Its environment and its job queue have its name where the template gives them one. */
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ce");

    @Test
    void theContextCpusEcsSettingsAndUpdatePolicyReachTheEnvironmentAndAnUpdateChangesThemInPlace() {
        stack.create(unmanaged("team-a", 8, "ENHANCED", true, 60, ""));
        String arn = assertSettings("team-a", 8, "ENHANCED", true, 60);
        stack.update(unmanaged("team-b", 16, "DISABLED", false, 120, ""), "UPDATE_COMPLETE");
        assertEquals(arn, assertSettings("team-b", 16, "DISABLED", false, 120));
    }

    @Test
    void aFailedUpdatePutsTheSettingsBack() {
        stack.create(unmanaged("team-a", 8, "ENHANCED", true, 60, ""));
        stack.update(unmanaged("team-b", 16, "DISABLED", false, 120, FAILING), "UPDATE_ROLLBACK_COMPLETE");
        assertSettings("team-a", 8, "ENHANCED", true, 60);
    }

    @Test
    void anEksConfigurationIsStoredAndAnUpdateChangesItsAccessEntry() {
        stack.create(eks("ENABLED"));
        EksConfiguration enabled = EksConfiguration.builder().eksClusterArn(CLUSTER).kubernetesNamespace("batch")
                .accessEntry(entry -> entry.desiredState("ENABLED")).build();
        assertEquals(enabled, environment(stack.name()).eksConfiguration());
        stack.update(eks("DISABLED"), "UPDATE_COMPLETE");
        assertEquals(enabled.toBuilder().accessEntry(entry -> entry.desiredState("DISABLED")).build(),
                environment(stack.name()).eksConfiguration());
    }

    @Test
    void otherSubnetsReplaceTheEnvironmentThatTheQueueUses() {
        stack.create(instances(true, "subnet-a", ""));
        String first = environmentOfTheQueue();
        ComputeResource resources = environment(first).computeResources();
        assertEquals("EC2", resources.typeAsString());
        assertEquals(4, resources.maxvCpus());
        assertEquals(List.of("subnet-a"), resources.subnets());
        assertEquals("batch", resources.launchTemplate().launchTemplateName());
        assertEquals(Map.of("Team", "Red"), resources.tags());

        stack.update(instances(true, "subnet-b", FAILING), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, environmentOfTheQueue());

        stack.update(instances(true, "subnet-b", ""), "UPDATE_COMPLETE");
        String second = environmentOfTheQueue();
        assertNotEquals(first, second);
        assertEquals(List.of("subnet-b"), environment(second).computeResources().subnets());
        assertEquals(List.of(), environments(first));
        CfnStackWaits.deleteStack(stack.name());
        assertEquals(List.of(), environments(second));
    }

    @Test
    void otherSubnetsChangeAnEnvironmentThatIsNotToBeReplaced() {
        stack.create(instances(false, "subnet-a", ""));
        String kept = environmentOfTheQueue();
        ComputeResource before = environment(kept).computeResources();
        assertEquals(List.of("subnet-a"), before.subnets());

        stack.update(instances(false, "subnet-b", FAILING), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, environment(kept).computeResources());

        stack.update(instances(false, "subnet-b", ""), "UPDATE_COMPLETE");
        assertEquals(kept, environmentOfTheQueue());
        assertEquals(before.toBuilder().subnets("subnet-b").build(), environment(kept).computeResources());
    }

    private BatchClient batch() {
        return stack.client(BatchClient.builder());
    }

    private String environmentOfTheQueue() {
        return batch().describeJobQueues(request -> request.jobQueues(stack.name())).jobQueues().getFirst()
                .computeEnvironmentOrder().getFirst().computeEnvironment();
    }

    private ComputeEnvironmentDetail environment(String name) {
        List<ComputeEnvironmentDetail> found = environments(name);
        assertEquals(1, found.size());
        return found.getFirst();
    }

    private List<ComputeEnvironmentDetail> environments(String name) {
        return batch().describeComputeEnvironments(request -> request.computeEnvironments(name))
                .computeEnvironments();
    }

    /** The ARN of the stack's environment, which has these settings. */
    private String assertSettings(String context, int cpus, String insights, boolean terminate, long minutes) {
        ComputeEnvironmentDetail found = environment(stack.name());
        assertEquals(context, found.context());
        assertEquals(cpus, found.unmanagedvCpus());
        assertEquals(EcsSettings.builder().containerInsights(insights).build(), found.ecsSettings());
        assertEquals(UpdatePolicy.builder().terminateJobsOnUpdate(terminate).jobExecutionTimeoutMinutes(minutes)
                .build(), found.updatePolicy());
        return found.computeEnvironmentArn();
    }

    private String unmanaged(String context, int cpus, String insights, boolean terminate, int minutes, String more) {
        return """
                {"Resources": {"Environment": {"Type": "AWS::Batch::ComputeEnvironment", "Properties": {
                  "ComputeEnvironmentName": "%s", "Type": "UNMANAGED", "Context": "%s", "UnmanagedvCpus": %d,
                  "EcsSettings": {"ContainerInsights": "%s"},
                  "UpdatePolicy": {"TerminateJobsOnUpdate": %s, "JobExecutionTimeoutMinutes": %d}}}%s}}"""
                .formatted(stack.name(), context, cpus, insights, terminate, minutes, more);
    }

    private String eks(String accessEntry) {
        return """
                {"Resources": {"Environment": {"Type": "AWS::Batch::ComputeEnvironment", "Properties": {
                  "ComputeEnvironmentName": "%s", "Type": "MANAGED",
                  "ComputeResources": {"Type": "EC2", "MinvCpus": 0, "MaxvCpus": 4, "InstanceTypes": ["m5.large"],
                    "Subnets": ["subnet-local"], "SecurityGroupIds": ["sg-local"],
                    "InstanceRole": "arn:aws:iam::000000000000:instance-profile/batch"},
                  "EksConfiguration": {"EksClusterArn": "%s", "KubernetesNamespace": "batch",
                    "AccessEntry": {"DesiredState": "%s"}}}}}}"""
                .formatted(stack.name(), CLUSTER, accessEntry);
    }

    /** An environment that CloudFormation names, and a job queue that uses it. */
    private String instances(boolean replace, String subnet, String more) {
        return """
                {"Parameters": {"Cpus": {"Type": "Number", "Default": 4}},
                 "Resources": {
                  "Environment": {"Type": "AWS::Batch::ComputeEnvironment", "Properties": {
                    "Type": "MANAGED", "ReplaceComputeEnvironment": %s,
                    "ComputeResources": {"Type": "EC2", "MaxvCpus": {"Ref": "Cpus"}, "InstanceTypes": ["m5.large"],
                      "Subnets": ["%s"], "SecurityGroupIds": ["sg-local"],
                      "InstanceRole": "arn:aws:iam::000000000000:instance-profile/batch",
                      "LaunchTemplate": {"LaunchTemplateName": "batch", "Version": "$Latest"},
                      "Tags": {"Team": "Red"}}}},
                  "Queue": {"Type": "AWS::Batch::JobQueue", "Properties": {"JobQueueName": "%s", "Priority": 1,
                    "ComputeEnvironmentOrder": [{"Order": 1, "ComputeEnvironment": {"Ref": "Environment"}}]}}%s}}"""
                .formatted(replace, subnet, stack.name(), more);
    }
}
