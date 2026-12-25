package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.TaskOverride;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a task starts only where Amazon ECS may assume its execution role and its task role. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EcsRoleTrustIntegrationTest {

    private static final String ACCOUNT = "357913579135";
    private static final String REGION = "us-east-1";
    private static final String ECS = "ecs-tasks.amazonaws.com";
    private static final String ANY_TASK = "arn:*:ecs:*:" + ACCOUNT + ":*";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EcsService ecs;

    @Inject
    IamService iam;

    private final String name = uniqueName("task-trust");

    @ParameterizedTest
    @CsvSource({
            "us-east-1, ecs-tasks.amazonaws.com, " + ANY_TASK + ", true",
            "us-east-1, ec2.amazonaws.com, " + ANY_TASK + ", false",
            "cn-north-1, ecs-tasks.amazonaws.com, " + ANY_TASK + ", true",
            "cn-north-1, ec2.amazonaws.com, " + ANY_TASK + ", false",
            "us-east-1, ecs-tasks.amazonaws.com, arn:aws:ecs:us-east-1:357913579135:*, true",
            "us-east-1, ecs-tasks.amazonaws.com, arn:aws:ecs:us-west-2:357913579135:*, false"})
    void theTrustPolicyOfEachRoleDecides(String region, String principal, String source, boolean starts) {
        String trusted = role(region, "/", name + "-other", ECS, ANY_TASK);
        String role = role(region, "/", name, principal, source);
        for (boolean execution : new boolean[]{true, false}) {
            RunTaskRequest request = task(region, execution ? trusted : role, execution ? role : trusted);
            if (starts) {
                assertEquals(1, run(region, request).size());
            } else {
                assertRefused(region, request, role);
            }
        }
    }

    @Test
    void anOverrideTakesThePlaceOfTheDefinitionsRole() {
        String trusted = role(REGION, "/", name, ECS, ANY_TASK);
        String untrusted = role(REGION, "/", name + "-other", "ec2.amazonaws.com", ANY_TASK);
        String absent = "arn:aws:iam::" + ACCOUNT + ":role/" + name + "-absent";

        RunTaskRequest request = task(REGION, trusted, trusted);
        request.setOverrides(new TaskOverride());
        request.getOverrides().setExecutionRoleArn(absent);
        assertRefused(REGION, request, absent);

        request = task(REGION, untrusted, untrusted);
        request.setOverrides(new TaskOverride());
        request.getOverrides().setTaskRoleArn(trusted);
        assertRefused(REGION, request, untrusted);
        request.getOverrides().setExecutionRoleArn(trusted);
        assertEquals(1, run(REGION, request).size());
    }

    @Test
    void aRoleGivenByItsNameIsTheAccountsRole() {
        role(REGION, "/team/", name, ECS, ANY_TASK);
        String untrusted = role(REGION, "/team/", name + "-other", "ec2.amazonaws.com", ANY_TASK);

        assertEquals(1, run(REGION, task(REGION, name, name)).size());
        assertRefused(REGION, task(REGION, name + "-other", null), untrusted);
        assertRefused(REGION, task(REGION, name + "-absent", null),
                "arn:aws:iam::" + ACCOUNT + ":role/" + name + "-absent");
    }

    @Test
    void aServiceStartsNoTaskWithARoleEcsMayNotAssume() {
        String role = role(REGION, "/", name, "ec2.amazonaws.com", ANY_TASK);
        RunTaskRequest task = task(REGION, role, null);
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster(name);
        request.setServiceName(name);
        request.setTaskDefinition(task.getTaskDefinition());
        request.setDesiredCount(1);
        EcsServiceModel service = RequestScopes.callAs(ACCOUNT, REGION, () -> ecs.createService(request, REGION));
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, REGION,
                () -> ecs.deleteService(name, name, true, REGION)));

        AwsException failed = assertThrows(AwsException.class, () -> RequestScopes.runAs(ACCOUNT, REGION,
                () -> ecs.awaitServiceStable(service)));

        assertTrue(failed.getMessage().endsWith(" Task launch failed: " + refusal(role)), failed.getMessage());
        assertEquals(List.of(), tasks(REGION));
    }

    private void assertRefused(String region, RunTaskRequest request, String role) {
        List<String> before = tasks(region);

        AwsException refused = assertThrows(AwsException.class, () -> run(region, request));

        assertEquals("ClientException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(refusal(role), refused.getMessage());
        assertEquals(before, tasks(region));
    }

    private static String refusal(String role) {
        return "ECS was unable to assume the role '" + role + "' that was provided for this task. Please verify that the"
                + " role being passed has the proper trust relationship and permissions and that your IAM user has"
                + " permissions to pass this role.";
    }

    private List<EcsTask> run(String region, RunTaskRequest request) {
        List<EcsTask> started = RequestScopes.callAs(ACCOUNT, region, () -> ecs.runTask(request, region));
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, region, () -> started.forEach(
                task -> ecs.stopTask(name, task.getTaskArn(), null, region))));
        return started;
    }

    private List<String> tasks(String region) {
        return RequestScopes.callAs(ACCOUNT, region, () -> ecs.listTasks(name, null, null, null, region));
    }

    /** A request for one task of a new definition with these roles, on an instance of this test's cluster. */
    private RunTaskRequest task(String region, String taskRole, String executionRole) {
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("nginx");
        container.setMemory(128);
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(name);
        request.setCount(1);
        request.setTaskDefinition(RequestScopes.callAs(ACCOUNT, region, () -> {
            ecs.createCluster(name, region);
            ecs.registerContainerInstance(name, null, List.of(), region);
            return ecs.registerTaskDefinition(name, List.of(container), null, null, null, taskRole, executionRole,
                    null, region).getTaskDefinitionArn();
        }));
        return request;
    }

    private String role(String region, String path, String roleName, String principal, String source) {
        String trust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                 "Action":"sts:AssumeRole","Condition":{"ArnLike":{"aws:SourceArn":"%s"},
                 "StringEquals":{"aws:SourceAccount":"%s"}}}]}
                """.formatted(principal, source, ACCOUNT);
        String arn = RequestScopes.callAs(ACCOUNT, region,
                () -> iam.createRole(roleName, path, trust, null, 3600, null).getArn());
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, region, () -> iam.deleteRole(roleName)));
        assertEquals("arn:" + AwsRegions.partitionFor(region) + ":iam::" + ACCOUNT + ":role" + path + roleName, arn);
        return arn;
    }
}
