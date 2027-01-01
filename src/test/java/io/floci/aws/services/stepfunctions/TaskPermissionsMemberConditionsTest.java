package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    // Where the authorizer reads the keys the same request made directly has, a cluster given by name gives the
    // task's RunTask the ARN of the cluster of that name, as a direct RunTask has it. The check of another action
    // does not take it.
    @Test
    void aClusterNameGivesItsArnWhereTheAuthorizerReadsTheRequestsKeys() throws Exception {
        List<Permission> permissions = permissions("default", authorizersLookups());

        assertEquals("ecs:RunTask", permissions.getFirst().action());
        assertEquals(List.of(CLUSTER), permissions.getFirst().conditionKeys().get("ecs:cluster"));
        permissions.stream().filter(permission -> !"ecs:RunTask".equals(permission.action()))
                .forEach(permission -> assertFalse(permission.conditionKeys().containsKey("ecs:cluster")));
    }

    /** A direct request names the model in a header, a Task in the member of the same name. */
    @Test
    void anInvocationCarriesItsTargetModelAsTheDirectRequestCondition() throws Exception {
        JsonNode request = JacksonConfig.jsonMapper().readTree(
                "{\"EndpointName\":\"churn\",\"Body\":\"1\",\"TargetModel\":\"company_a/model.tar.gz\"}");
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn("arn:aws:states:eu-west-1:111122223333:stateMachine:machine");

        Permission invoke = TaskPermissions.of(
                StatesIntegration.parse("arn:aws:states:::aws-sdk:sagemakerruntime:invokeEndpoint").orElseThrow(),
                request, machine, null, null, false,
                new TaskPermissions.ControlServices(null, null, null, null, null), authorizersLookups())
                .orElseThrow().permissions().getFirst();

        assertEquals("sagemaker:InvokeEndpoint", invoke.action());
        assertEquals(List.of("company_a/model.tar.gz"), invoke.conditionKeys().get("sagemaker:TargetModel"));
    }

    private static TaskPermissions.RequestLookups authorizersLookups() {
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId("111122223333");
        requestContext.setRegion("eu-west-1");
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultRegion()).thenReturn("eu-west-1");
        IamConditionContextResolver conditions = new IamConditionContextResolver(null, null, null, null, null,
                TaskPermissionsMemberConditionsTest.<RequestConditionSpelling>none(),
                TaskPermissionsMemberConditionsTest.<StoredResourceArns>none(), null, requestContext,
                new RegionResolver("eu-west-1", "111122223333"), config, null, mock(ResolvedServiceCatalog.class));
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(mock(IamService.class),
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), none(), new ResourceArnBuilder(), conditions,
                new PassedRoleLookups(null, List.of()));
        LambdaTaskAuthorizer authorizer = new LambdaTaskAuthorizer(null, null, null, null, access);
        return new TaskPermissions.RequestLookups(new PassedRoleLookups(null, List.of()), null,
                authorizer::requestConditionSpellingFor, authorizer::checkContexts);
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> none() {
        Instance<T> instance = mock(Instance.class);
        when(instance.isUnsatisfied()).thenReturn(true);
        when(instance.iterator()).thenAnswer(invocation -> List.<T>of().iterator());
        return instance;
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
