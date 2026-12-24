package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The task sets a stack makes in a service with an external deployment controller, and which of them is primary. */
@QuarkusTest
class CloudFormationTaskSetIntegrationTest {

    private static final String ACCOUNT = "528374169043";

    @Inject
    EcsService ecs;

    @Test
    void taskSetsAndThePrimaryOneFollowTheTemplate() {
        String name = "sets-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, name, template(name, 50, "one", "Blue", ""),
                        "CREATE_COMPLETE");
                String blue = output(created, "Blue");
                String green = output(created, "Green");
                assertEquals(name + "|" + name + "|" + blue, output(created, "BlueRef"));
                assertEquals(name + "|" + name, output(created, "PrimaryRef"));
                assertHeld(name, blue, 50, "one", blue);

                CfnStackWaits.updateStack(cfn, name, template(name, 80, "two", "Green",
                        failingResourceAfter("Primary")), "UPDATE_ROLLBACK_COMPLETE");
                assertHeld(name, blue, 50, "one", blue);

                CfnStackWaits.updateStack(cfn, name, template(name, 80, "two", "Green", ""), "UPDATE_COMPLETE");
                assertHeld(name, blue, 80, "two", green);

                CfnStackWaits.updateStack(cfn, name, """
                        {"Resources": {%s}}""".formatted(service(name)), "UPDATE_COMPLETE");
                assertEquals(List.of(), taskSets(name));
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    private void assertHeld(String name, String id, double percent, String step, String primary) {
        TaskSet held = taskSets(name).stream().filter(each -> id.equals(each.getId())).findFirst().orElseThrow();
        assertEquals(percent, held.getScaleValue());
        assertEquals(Map.of("Step", step), RequestScopes.callAs(ACCOUNT, Region.US_EAST_1.id(),
                () -> ecs.storedTags(held.getTaskSetArn())));
        assertEquals(List.of(primary), taskSets(name).stream().filter(each -> "PRIMARY".equals(each.getStatus()))
                .map(TaskSet::getId).toList());
    }

    private List<TaskSet> taskSets(String name) {
        return RequestScopes.callAs(ACCOUNT, Region.US_EAST_1.id(),
                () -> ecs.describeTaskSets(name, name, List.of(), Region.US_EAST_1.id()));
    }

    private static String service(String name) {
        return """
                "Cluster": {"Type": "AWS::ECS::Cluster", "Properties": {"ClusterName": "%1$s"}},
                "Task": {"Type": "AWS::ECS::TaskDefinition", "Properties": {"Family": "%1$s",
                  "ContainerDefinitions": [{"Name": "app", "Image": "busybox", "Memory": 64}]}},
                "Service": {"Type": "AWS::ECS::Service", "Properties": {"ServiceName": "%1$s",
                  "Cluster": {"Ref": "Cluster"}, "TaskDefinition": {"Ref": "Task"},
                  "DesiredCount": 0, "DeploymentController": {"Type": "EXTERNAL"}}}"""
                .formatted(name);
    }

    private static String template(String name, int percent, String step, String primary, String more) {
        return """
                {"Resources": {%1$s,
                  "Blue": {"Type": "AWS::ECS::TaskSet", "Properties": {"Cluster": {"Ref": "Cluster"},
                    "Service": {"Ref": "Service"}, "TaskDefinition": {"Ref": "Task"},
                    "Scale": {"Unit": "PERCENT", "Value": %2$d}, "Tags": [{"Key": "Step", "Value": "%3$s"}]}},
                  "Green": {"Type": "AWS::ECS::TaskSet", "Properties": {"Cluster": {"Ref": "Cluster"},
                    "Service": {"Ref": "Service"}, "TaskDefinition": {"Ref": "Task"}}},
                  "Primary": {"Type": "AWS::ECS::PrimaryTaskSet", "DependsOn": ["Blue", "Green"], "Properties": {
                    "Cluster": {"Ref": "Cluster"}, "Service": {"Ref": "Service"},
                    "TaskSetId": {"Fn::GetAtt": ["%4$s", "Id"]}}}%5$s},
                 "Outputs": {
                  "BlueRef": {"Value": {"Ref": "Blue"}}, "PrimaryRef": {"Value": {"Ref": "Primary"}},
                  "Blue": {"Value": {"Fn::GetAtt": ["Blue", "Id"]}},
                  "Green": {"Value": {"Fn::GetAtt": ["Green", "Id"]}}}}"""
                .formatted(service(name), percent, step, primary, more);
    }
}
