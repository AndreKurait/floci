package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.Command;
import software.amazon.awssdk.services.ssm.model.CommandInvocation;
import software.amazon.awssdk.services.ssm.model.SsmException;
import software.amazon.awssdk.services.ssm.model.Target;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A command sent to {@code Targets} runs on the managed nodes that they name by their IDs. */
@QuarkusTest
class SsmCommandTargetsSdkIntegrationTest extends SsmCommandIntegrationFixture {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = Region.US_EAST_1.id();

    @ParameterizedTest
    @ValueSource(strings = {"InstanceIds", "instanceids"})
    void aCommandRunsOnEveryManagedNodeThatItsTargetNames(String key) {
        String first = managedNode();
        String second = managedNode();
        String other = managedNode();
        Target target = Target.builder().key(key).values(first, second, nodeId()).build();
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            Command sent = send(ssm, target);

            assertAll(() -> assertEquals(2, sent.targetCount()),
                    () -> assertEquals(List.of(target), sent.targets()),
                    () -> assertEquals(List.of(), sent.instanceIds()),
                    () -> assertEquals("InProgress", sent.statusAsString()),
                    () -> assertEquals(Set.of(first, second), invokedNodes(ssm, sent)),
                    () -> assertEquals(1, ssm.listCommands(r -> r.instanceId(first)).commands().size()));
        } finally {
            assertAll(() -> cleanupCommands(ACCOUNT, REGION, first), () -> cleanupCommands(ACCOUNT, REGION, second),
                    () -> cleanupCommands(ACCOUNT, REGION, other));
        }
    }

    @Test
    void aTargetWithoutAManagedNodeLeavesNothingToDo() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String node = nodeId();
            String id = send(ssm, Target.builder().key("InstanceIds").values(node).build()).commandId();
            Command listed = ssm.listCommands(r -> r.commandId(id)).commands().getFirst();

            assertAll(() -> assertEquals("Success", listed.statusAsString()),
                    () -> assertEquals("NoInstancesInTag", listed.statusDetails()),
                    () -> assertEquals(0, listed.targetCount()),
                    () -> assertEquals(Set.of(), invokedNodes(ssm, listed)));
            deleteCommand(ACCOUNT, REGION, id, node);
        }
    }

    @Test
    void anEmptyListOfTargetsNamesNoNode() {
        String node = managedNode();
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            SsmException refused = assertThrows(SsmException.class, () -> ssm.sendCommand(r -> r
                    .documentName("AWS-RunShellScript").targets(List.of())
                    .parameters(Map.of("commands", List.of("true")))));
            Command sent = ssm.sendCommand(r -> r.documentName("AWS-RunShellScript").targets(List.of())
                    .instanceIds(node).parameters(Map.of("commands", List.of("true")))).command();

            assertAll(() -> assertEquals("InvalidInstanceId", refused.awsErrorDetails().errorCode()),
                    () -> assertEquals(List.of(node), sent.instanceIds()),
                    () -> assertEquals(Set.of(node), invokedNodes(ssm, sent)));
        } finally {
            cleanupCommands(ACCOUNT, REGION, node);
        }
    }

    @Test
    void otherKindsOfTargetsAreRefused() {
        String node = managedNode();
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertAll(() -> assertUnsupported(() -> send(ssm, Target.builder().key("tag:Name").values("web").build())),
                    () -> assertUnsupported(() -> send(ssm, Target.builder().key("InstanceIds").values("*").build())),
                    () -> assertUnsupported(() -> send(ssm, Target.builder().key("InstanceIds").values(node, "x").build())),
                    () -> assertRefused("ValidationException", () -> send(ssm, Target.builder().key("InstanceIds").build())),
                    () -> assertRefused("ValidationException", () -> send(ssm, Target.builder().values(node).build())),
                    () -> assertRefused("ValidationException", () -> send(ssm, Target.builder().key("InstanceIds")
                            .values(Collections.nCopies(51, node)).build())),
                    () -> assertRefused("ValidationException", () -> ssm.sendCommand(r -> r
                            .documentName("AWS-RunShellScript").parameters(Map.of("commands", List.of("true")))
                            .targets(Collections.nCopies(6, Target.builder().key("InstanceIds").values(node).build())))),
                    () -> assertUnsupported(() -> ssm.sendCommand(r -> r.documentName("AWS-RunShellScript")
                            .parameters(Map.of("commands", List.of("true"))).instanceIds(node)
                            .targets(Target.builder().key("InstanceIds").values(node).build()))));
        }
    }

    private static void assertUnsupported(Executable operation) {
        assertRefused("UnsupportedOperation", operation);
    }

    private static void assertRefused(String code, Executable operation) {
        SsmException refused = assertThrows(SsmException.class, operation);
        assertEquals(400, refused.statusCode());
        assertEquals(code, refused.awsErrorDetails().errorCode());
    }

    private static Command send(SsmClient ssm, Target target) {
        return ssm.sendCommand(r -> r.documentName("AWS-RunShellScript").targets(target)
                .parameters(Map.of("commands", List.of("true")))).command();
    }

    private static Set<String> invokedNodes(SsmClient ssm, Command command) {
        return ssm.listCommandInvocations(r -> r.commandId(command.commandId())).commandInvocations().stream()
                .map(CommandInvocation::instanceId).collect(Collectors.toSet());
    }

    private String managedNode() {
        String node = nodeId();
        RequestScopes.runAs(ACCOUNT, REGION, () -> commandService.updateInstanceInformation(
                JacksonConfig.jsonMapper().createObjectNode().put("InstanceId", node), REGION));
        return node;
    }

    private static String nodeId() {
        return "mi-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
    }
}
