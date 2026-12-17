package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class TaskPermissionsMemberConditionsTest {

    private static final String TASK = "arn:aws:ecs:eu-west-1:111122223333:task-definition/orders:7";
    private static final String CLUSTER = "arn:aws:ecs:eu-west-1:111122223333:cluster/default";

    @Test
    void aTaskCarriesTheClusterArnAsTheDirectRequestCondition() throws Exception {
        Permission permission = permissions(CLUSTER).getFirst();

        assertEquals("ecs:RunTask", permission.action());
        assertEquals(TASK, permission.resourceArn());
        assertEquals(List.of(CLUSTER), permission.conditionKeys().get("ecs:cluster"));
    }

    @Test
    void aClusterNameIsNotInventedIntoAnArnCondition() throws Exception {
        List<Permission> permissions = permissions("default");

        assertEquals("ecs:RunTask", permissions.getFirst().action());
        assertEquals(TASK, permissions.getFirst().resourceArn());
        permissions.forEach(permission -> assertFalse(permission.conditionKeys().containsKey("ecs:cluster")));
    }

    private static List<Permission> permissions(String cluster) throws Exception {
        return permissions(cluster, TaskPermissions.RequestLookups.NONE);
    }

    static List<Permission> permissions(String cluster, TaskPermissions.RequestLookups lookups) throws Exception {
        JsonNode request = JacksonConfig.jsonMapper().readTree("{\"TaskDefinition\":\"orders\",\"Cluster\":\""
                + cluster + "\"}");
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn("arn:aws:states:eu-west-1:111122223333:stateMachine:machine");
        StoredResourceArns resources = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ecs";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return "task-definition".equals(type) && List.of("orders").equals(names)
                        ? Optional.of(TASK) : Optional.empty();
            }

            @Override
            public Optional<String> findDefault(String type, String region) {
                return "cluster".equals(type) ? Optional.of(CLUSTER) : Optional.empty();
            }
        };
        return TaskPermissions.of(StatesIntegration.parse("arn:aws:states:::ecs:runTask").orElseThrow(), request,
                machine, null, resources, false,
                new TaskPermissions.ControlServices(null, null, null, null, null), lookups).orElseThrow().permissions();
    }
}
