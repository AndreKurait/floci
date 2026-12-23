package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.DesiredStatus;
import software.amazon.awssdk.services.ecs.model.SchedulingStrategy;
import software.amazon.awssdk.services.ecs.model.Service;
import software.amazon.awssdk.services.ecs.model.Task;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code SchedulingStrategy} of {@code AWS::ECS::Service}: a daemon runs once on each container instance of its cluster. */
@QuarkusTest
class CloudFormationEcsDaemonServiceIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-daemon");

    @Test
    void aDaemonServiceRunsOnEveryContainerInstanceAndAnotherStrategyReplacesIt() {
        EcsClient ecs = stack.client(EcsClient.builder());
        ecs.createCluster(request -> request.clusterName(stack.name()));
        Set<String> instances = Set.of(register(ecs), register(ecs));

        String daemonArn = service(stack.create(template("\"SchedulingStrategy\": \"DAEMON\"")));

        Service daemon = describe(ecs, daemonArn);
        assertEquals(SchedulingStrategy.DAEMON, daemon.schedulingStrategy());
        assertEquals(2, daemon.desiredCount());
        assertEquals(2, daemon.runningCount());
        assertEquals(instances, runningTasks(ecs).stream().map(Task::containerInstanceArn).collect(Collectors.toSet()));

        String replicaArn = service(stack.update(template("\"DesiredCount\": 1"), "UPDATE_COMPLETE"));

        assertNotEquals(daemonArn, replicaArn);
        Service replica = describe(ecs, replicaArn);
        assertEquals(SchedulingStrategy.REPLICA, replica.schedulingStrategy());
        assertEquals(1, replica.runningCount());
        assertEquals("INACTIVE", describe(ecs, daemonArn).status());
    }

    private String register(EcsClient ecs) {
        return ecs.registerContainerInstance(request -> request.cluster(stack.name()))
                .containerInstance().containerInstanceArn();
    }

    private Service describe(EcsClient ecs, String arn) {
        return ecs.describeServices(request -> request.cluster(stack.name()).services(arn)).services().getFirst();
    }

    private List<Task> runningTasks(EcsClient ecs) {
        List<String> arns = ecs.listTasks(request -> request.cluster(stack.name()).desiredStatus(DesiredStatus.RUNNING))
                .taskArns();
        return ecs.describeTasks(request -> request.cluster(stack.name()).tasks(arns)).tasks();
    }

    private static String service(Stack stack) {
        return stack.outputs().getFirst().outputValue();
    }

    private String template(String strategy) {
        return """
                {"Resources": {
                  "Task": {"Type": "AWS::ECS::TaskDefinition", "Properties": {"Family": "%1$s", "NetworkMode": "host",
                    "ContainerDefinitions": [{"Name": "agent", "Image": "nginx:alpine", "Memory": 128}]}},
                  "Agent": {"Type": "AWS::ECS::Service", "Properties": {"Cluster": "%1$s", "LaunchType": "EC2",
                    "TaskDefinition": {"Ref": "Task"}, %2$s}}},
                 "Outputs": {"Service": {"Value": {"Ref": "Agent"}}}}
                """.formatted(stack.name(), strategy);
    }
}
