package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.LogsRequests.logs;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;

/** A stack goes back to an ECS service that an earlier version took and that is refused today. */
@QuarkusTest
class CloudFormationEcsEarlierRollbackIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @InjectSpy
    EcsService ecs;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedUpdatePutsBackWhatIsRefusedToday(boolean rollbackStack) {
        String name = "ecs-earlier-" + Long.toString(System.nanoTime(), 36);
        String group = "/" + name;
        logs("CreateLogGroup", Map.of("logGroupName", group)).then().statusCode(200);
        // A service packs its tasks by their CPU or memory alone.
        String earlier = template(name, "instanceId", "");
        try {
            doAnswer(call -> ecs.recreateService(call.getArgument(0), call.getArgument(1)))
                    .when(ecs).createService(any(), anyString());
            submit("CreateStack", name, earlier, false);
            CfnStackWaits.awaitStatus(name, "CREATE_COMPLETE");
            doCallRealMethod().when(ecs).createService(any(), anyString());

            submit("UpdateStack", name, template(name, "memory", """
                    , "Name": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s"}},
                    "Taken": {"Type": "AWS::Logs::LogGroup", "DependsOn": "Service",
                      "Properties": {"LogGroupName": {"Fn::GetAtt": ["Name", "Value"]}}}""".formatted(group)),
                    rollbackStack);
            if (rollbackStack) {
                CfnStackWaits.awaitStatus(name, "UPDATE_FAILED");
                assertEquals(List.of(Map.of("type", "binpack", "field", "memory")), packedBy(name));
                CfnRequests.cfn("RollbackStack", name).when().post("/").then().statusCode(200);
            }
            CfnStackWaits.awaitStatus(name, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of(Map.of("type", "binpack", "field", "instanceId")), packedBy(name));
        } finally {
            CfnStackWaits.deleteStack(name);
            logs("DeleteLogGroup", Map.of("logGroupName", group)).then().statusCode(200);
        }
    }

    private Object packedBy(String name) {
        return RequestScopes.callAs(ACCOUNT, REGION,
                () -> ecs.describeServices(name, List.of(name), REGION).getFirst()).getUnparsed()
                .get("placementStrategy");
    }

    private static void submit(String action, String stack, String template, boolean disableRollback) {
        CfnRequests.cfn(action, stack).formParam("TemplateBody", template)
                .formParam("DisableRollback", disableRollback)
                .when().post("/").then().statusCode(200);
    }

    private static String template(String name, String field, String more) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::ECS::Cluster", "Properties": {"ClusterName": "%1$s"}},
                  "Task": {"Type": "AWS::ECS::TaskDefinition", "Properties": {"Family": "%1$s",
                    "ContainerDefinitions": [{"Name": "app", "Image": "busybox", "Memory": 64}]}},
                  "Service": {"Type": "AWS::ECS::Service", "Properties": {"ServiceName": "%1$s",
                    "Cluster": {"Ref": "Cluster"}, "TaskDefinition": {"Ref": "Task"}, "DesiredCount": 0,
                    "PlacementStrategies": [{"Type": "binpack", "Field": "%2$s"}]}}%3$s}}"""
                .formatted(name, field, more);
    }
}
