package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request a service sends as a role needs {@code iam:PassRole} on the roles of the task definition it starts, as the
 * same request made directly does, whichever service asks. The definition is the one of its name in the role's account:
 * the service asks outside a request of that account, and the default account holds another of the same name here.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RoleRequestPassedRolesIntegrationTest {

    private static final String ACCOUNT = "111122223333";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-1";

    @Inject
    RoleResourceAccessAuthorizer roleAccess;

    @Inject
    IamService iam;

    @Inject
    EcsService ecs;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String family = "nightly-" + suffix;

    @Test
    void startingATaskPassesTheRoleOfItsDefinition() {
        String taskRole = createRole(ACCOUNT, "task-" + suffix, "ecs-tasks.amazonaws.com");
        String starter = createRole(ACCOUNT, "starter-" + suffix, "scheduler.amazonaws.com");
        registerTaskDefinition(ACCOUNT, taskRole);
        registerTaskDefinition(DEFAULT_ACCOUNT, null);
        allow(starter, "ecs:RunTask", "*");

        assertThat(runTaskRefusal(starter).orElse("allowed"),
                allOf(containsString("iam:PassRole"), containsString(taskRole)));

        allow(starter, "iam:PassRole", taskRole);
        assertEquals(Optional.empty(), runTaskRefusal(starter));
    }

    private Optional<String> runTaskRefusal(String roleArn) {
        return roleAccess.requestRefusal(roleArn, "ecs:RunTask", SentRequest.json(JacksonConfig.jsonMapper()
                .createObjectNode().put("taskDefinition", family)), "aws", REGION, ACCOUNT);
    }

    private String createRole(String account, String name, String service) {
        String arn = RequestScopes.callAs(account, () -> iam.createRole(name, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                  "Action":"sts:AssumeRole"}]}""".formatted(service), null, 3600, Map.of()).getArn());
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteRole(name)));
        return arn;
    }

    private void allow(String roleArn, String action, String resource) {
        String name = roleArn.substring(roleArn.lastIndexOf('/') + 1);
        String policy = action.replace(':', '-');
        RequestScopes.runAs(ACCOUNT, () -> iam.putRolePolicy(name, policy, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource)));
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, () -> iam.deleteRolePolicy(name, policy)));
    }

    private void registerTaskDefinition(String account, String taskRole) {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:latest");
        String arn = RequestScopes.callAs(account, REGION, () -> ecs.registerTaskDefinition(family, List.of(app),
                NetworkMode.bridge, null, null, taskRole, null, null, REGION).getTaskDefinitionArn());
        cleanup.register(() -> RequestScopes.runAs(account, REGION, () -> ecs.deregisterTaskDefinition(arn, REGION)));
    }
}
