package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.JobQueueDetail;
import software.amazon.awssdk.services.batch.model.JobStateTimeLimitAction;
import software.amazon.awssdk.services.batch.model.ServiceEnvironmentOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudFormationBatchJobQueueSettingsIntegrationTest {

    /** Its queue, compute environment and scheduling policy have its name. */
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-jq");

    @Test
    void schedulingPolicyAndTimeLimitActionsReachTheQueueAndAnUpdateRewritesThem() {
        String policy = schedulingPolicy();
        stack.create(limited(policy, "CANCEL", 900, "waited", ""));
        assertLimited(policy, "CANCEL", 900, "waited");
        stack.update(limited(policy, "TERMINATE", 1200, "stuck", ""), "UPDATE_COMPLETE");
        assertLimited(policy, "TERMINATE", 1200, "stuck");
    }

    @Test
    void aFailedUpdatePutsTheTimeLimitActionsBack() {
        String policy = schedulingPolicy();
        stack.create(limited(policy, "CANCEL", 900, "waited", ""));
        stack.update(limited(policy, "TERMINATE", 1200, "stuck", CfnStackWaits.failingResourceAfter("Queue")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertLimited(policy, "CANCEL", 900, "waited");
    }

    @Test
    void serviceEnvironmentOrderReachesATrainingQueueAndAnUpdateRewritesIt() {
        stack.create(training("{\"Order\": 1, \"ServiceEnvironment\": \"se-one\"}"));
        assertEquals("SAGEMAKER_TRAINING", queue().jobQueueTypeAsString());
        assertEquals(List.of(serviceEnvironment(1, "se-one")), queue().serviceEnvironmentOrder());
        stack.update(training("{\"Order\": 1, \"ServiceEnvironment\": \"se-two\"}, "
                + "{\"Order\": 2, \"ServiceEnvironment\": \"se-one\"}"), "UPDATE_COMPLETE");
        assertEquals(List.of(serviceEnvironment(1, "se-two"), serviceEnvironment(2, "se-one")),
                queue().serviceEnvironmentOrder());
    }

    private String schedulingPolicy() {
        return stack.client(BatchClient.builder()).createSchedulingPolicy(request -> request.name(stack.name())).arn();
    }

    private JobQueueDetail queue() {
        List<JobQueueDetail> found = stack.client(BatchClient.builder())
                .describeJobQueues(request -> request.jobQueues(stack.name())).jobQueues();
        assertEquals(1, found.size());
        return found.getFirst();
    }

    private void assertLimited(String policy, String action, int seconds, String reason) {
        assertEquals(policy, queue().schedulingPolicyArn());
        assertEquals(List.of(JobStateTimeLimitAction.builder().action(action).maxTimeSeconds(seconds).reason(reason)
                .state("RUNNABLE").build()), queue().jobStateTimeLimitActions());
    }

    private static ServiceEnvironmentOrder serviceEnvironment(int order, String name) {
        return ServiceEnvironmentOrder.builder().order(order).serviceEnvironment(name).build();
    }

    private String limited(String policy, String action, int seconds, String reason, String more) {
        return """
                {"Resources": {
                  "Compute": {"Type": "AWS::Batch::ComputeEnvironment", "Properties": {
                    "ComputeEnvironmentName": "%1$s", "Type": "MANAGED",
                    "ComputeResources": {"Type": "FARGATE", "MaxvCpus": 4, "Subnets": ["subnet-local"],
                      "SecurityGroupIds": ["sg-local"]}}},
                  "Queue": {"Type": "AWS::Batch::JobQueue", "Properties": {
                    "JobQueueName": "%1$s", "Priority": 1, "SchedulingPolicyArn": "%2$s",
                    "ComputeEnvironmentOrder": [{"Order": 1, "ComputeEnvironment": {"Ref": "Compute"}}],
                    "JobStateTimeLimitActions": [{"Action": "%3$s", "MaxTimeSeconds": %4$d, "Reason": "%5$s",
                      "State": "RUNNABLE"}]}}%6$s}}"""
                .formatted(stack.name(), policy, action, seconds, reason, more);
    }

    private String training(String serviceEnvironments) {
        return """
                {"Resources": {"Queue": {"Type": "AWS::Batch::JobQueue", "Properties": {
                  "JobQueueName": "%s", "JobQueueType": "SAGEMAKER_TRAINING", "Priority": 1,
                  "ServiceEnvironmentOrder": [%s]}}}}""".formatted(stack.name(), serviceEnvironments);
    }
}
