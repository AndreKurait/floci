package io.floci.aws.services.ssm;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Direct execution runs a command in the container of an instance only where {@code SendCommand} was authorized for it:
 * in the Region of the request, whose ARN of the instance the caller's policy decides on.
 */
@QuarkusTest
@TestProfile(SsmDirectCommandRegionIamIntegrationTest.Profile.class)
class SsmDirectCommandRegionIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CONTAINER = "container-1";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Inject
    Ec2Service ec2Service;

    @Inject
    SsmCommandService commands;

    @InjectMock
    DockerClient docker;

    /** The grant holds for the instance's ARN in the Region of the request, and the instance is in another Region. */
    @Test
    void aCommandDoesNotRunInTheContainerOfAnInstanceOfAnotherRegion() throws Exception {
        String instance = instanceInContainer(Region.US_EAST_1);
        SsmClient admin = client("test", "test", Region.US_WEST_2);
        cleanup.register(admin::close);
        try (SignedIamUsers.User user = user("us-west-2", instance);
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey(), Region.US_WEST_2);
             SsmClient local = client(user.accessKeyId(), user.secretAccessKey(), Region.US_EAST_1)) {
            assertAwsError("AccessDeniedException", 400, () -> send(local, instance));
            String command = send(actor, instance);
            cleanup.register(() -> admin.cancelCommand(request -> request.commandId(command)));

            // It waits for an agent in the Region of the request, and the instance's agent asks in its own.
            assertEquals("Pending", invocation(admin, command, instance).statusAsString());
            assertEquals(0, messages("us-east-1", instance));
            assertEquals(1, messages("us-west-2", instance));
            verify(docker, never()).execCreateCmd(any());
        }
    }

    @Test
    void aCommandRunsInTheContainerOfAnInstanceOfItsRegion() throws Exception {
        String instance = instanceInContainer(Region.US_EAST_1);
        SsmClient admin = client("test", "test", Region.US_EAST_1);
        cleanup.register(admin::close);
        try (SignedIamUsers.User user = user("us-east-1", instance);
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey(), Region.US_EAST_1)) {
            String command = send(actor, instance);
            await().untilAsserted(() -> assertEquals("reached " + CONTAINER,
                    invocation(admin, command, instance).standardErrorContent()));
        }
    }

    /** As a REST API of us-east-1 sends a command whose integration names us-west-2. */
    @Test
    void aCommandRunsInItsOwnRegionWhateverTheRegionOfTheRequestServed() {
        String instance = instanceInContainer(Region.US_WEST_2);
        SsmClient admin = client("test", "test", Region.US_WEST_2);
        cleanup.register(admin::close);
        JsonNode request = JacksonConfig.jsonMapper().valueToTree(Map.of("DocumentName", "AWS-RunShellScript",
                "InstanceIds", List.of(instance), "Parameters", Map.of("commands", List.of("true"))));

        String command = RequestScopes.callAs(ACCOUNT, "us-east-1", () -> commands.sendCommand(request, "us-west-2"))
                .getCommandId();

        await().untilAsserted(() -> assertEquals("reached " + CONTAINER,
                invocation(admin, command, instance).standardErrorContent()));
    }

    /** An instance of {@code region} with a running container, in which every command fails. */
    private String instanceInContainer(Region region) {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", "test", region, endpoint);
        cleanup.register(ec2::close);
        String instance = ec2.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                .instanceType("t3.micro").minCount(1).maxCount(1)).instances().getFirst().instanceId();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(instance)));
        ec2Service.findInstanceForAccount(ACCOUNT, region.id(), instance).orElseThrow()
                .setDockerContainerId(CONTAINER);
        when(docker.execCreateCmd(CONTAINER)).thenThrow(new IllegalStateException("reached " + CONTAINER));
        return instance;
    }

    /** One who may run shell commands on {@code instance} in {@code region} alone. */
    private SignedIamUsers.User user(String region, String instance) throws Exception {
        return SignedIamUsers.createUser(endpoint, "command-region-", "command",
                JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17", "Statement",
                        Map.of("Effect", "Allow", "Action", "ssm:SendCommand", "Resource", List.of(
                                "arn:aws:ssm:" + region + "::document/AWS-RunShellScript",
                                "arn:aws:ec2:" + region + ":" + ACCOUNT + ":instance/" + instance)))));
    }

    private static String send(SsmClient actor, String instance) {
        return actor.sendCommand(request -> request.documentName("AWS-RunShellScript").instanceIds(instance)
                .parameters(Map.of("commands", List.of("true")))).command().commandId();
    }

    private static GetCommandInvocationResponse invocation(SsmClient client, String command, String instance) {
        return client.getCommandInvocation(request -> request.commandId(command).instanceId(instance));
    }

    /** How many commands the agent of {@code instance} is given when it asks in {@code region}. */
    private int messages(String region, String instance) {
        return RequestScopes.callAs(ACCOUNT, region, () -> commands.getMessages(instance, "", 30).size());
    }

    private SsmClient client(String access, String secret, Region region) {
        return AwsTestClients.create(SsmClient.builder(), access, secret, region, endpoint);
    }

    public static class Profile extends SignedIamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.ssm.direct-command-execution-enabled", "true");
            return overrides;
        }
    }
}
