package io.floci.aws.services.ssm;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.both;
import static io.floci.aws.testing.IamTestPolicies.deny;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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

    private static final String CONTAINER = "container-1";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @TestHTTPResource
    URI endpoint;

    @Inject
    Ec2Service ec2Service;

    @Inject
    SsmCommandService commands;

    @InjectMock
    DockerClient docker;

    /**
     * The request is checked on the instance's ARN in the request's Region, and the instance is in another. A grant for
     * the checked ARN alone does not run the command there, and a Deny on the ARN of the instance is not passed by.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommandDoesNotRunInTheContainerOfAnInstanceOfAnotherRegion(boolean deniedThere) {
        String instance = instanceInContainer(Region.US_EAST_1);
        SsmClient admin = account.client(SsmClient.builder(), Region.US_WEST_2);
        String policy = deniedThere ? both(allow("\"*\"", "*"), deny(allow("\"ssm:SendCommand\"",
                "arn:aws:ec2:us-east-1:" + account.id() + ":instance/" + instance))) : grant("us-west-2", instance);
        AccessKey user = account.user(policy);
        SsmClient actor = account.client(SsmClient.builder(), Region.US_WEST_2,
                AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()));
        SsmClient local = account.client(SsmClient.builder(), user);
        assertAwsError("AccessDeniedException", 400, () -> send(local, instance));
        String command = send(actor, instance);

        // It waits for an agent in the Region of the request, and the instance's agent asks in its own.
        assertEquals("Pending", invocation(admin, command, instance).statusAsString());
        assertEquals(0, messages("us-east-1", instance));
        assertEquals(1, messages("us-west-2", instance));
        verify(docker, never()).execCreateCmd(any());
    }

    @Test
    void aCommandRunsInTheContainerOfAnInstanceOfItsRegion() {
        String instance = instanceInContainer(Region.US_EAST_1);
        SsmClient admin = account.client(SsmClient.builder(), Region.US_EAST_1);
        SsmClient actor = account.userClient(SsmClient.builder(), grant("us-east-1", instance));
        String command = send(actor, instance);
        await().untilAsserted(() -> assertEquals("reached " + CONTAINER,
                invocation(admin, command, instance).standardErrorContent()));
    }

    /** As a REST API of us-east-1 sends a command whose integration names us-west-2. */
    @Test
    void aCommandRunsInItsOwnRegionWhateverTheRegionOfTheRequestServed() {
        String instance = instanceInContainer(Region.US_WEST_2);
        SsmClient admin = account.client(SsmClient.builder(), Region.US_WEST_2);
        JsonNode request = JacksonConfig.jsonMapper().valueToTree(Map.of("DocumentName", "AWS-RunShellScript",
                "InstanceIds", List.of(instance), "Parameters", Map.of("commands", List.of("true"))));

        String command = RequestScopes.callAs(account.id(), "us-east-1",
                () -> commands.sendCommand(request, "us-west-2")).getCommandId();

        await().untilAsserted(() -> assertEquals("reached " + CONTAINER,
                invocation(admin, command, instance).standardErrorContent()));
    }

    /** The document is AWS's own, whose ARN names no account: the integration's role needs the grant alone. */
    @Test
    void anIntegrationsRoleSendsACommandOnlyWhereItsPolicyAllowsIt() {
        String instance = instanceInContainer(Region.US_WEST_2);
        SsmClient admin = account.client(SsmClient.builder(), Region.US_WEST_2);

        String refused = sendThroughAnApi("us-west-2", role(grant("us-east-1", instance)), instance).asString();
        assertTrue(refused.contains("is not authorized to perform: ssm:SendCommand on resource: "
                + "arn:aws:ssm:us-west-2::document/AWS-RunShellScript"), refused);
        verify(docker, never()).execCreateCmd(any());

        Response sent = sendThroughAnApi("us-west-2", role(grant("us-west-2", instance)), instance);
        String command = sent.path("Command.CommandId");
        assertNotNull(command, sent::asString);
        await().untilAsserted(() -> assertEquals("reached " + CONTAINER,
                invocation(admin, command, instance).standardErrorContent()));
    }

    /** The answer of a REST API of us-east-1 whose integration sends a command in {@code region} as {@code role}. */
    private Response sendThroughAnApi(String region, String role, String instance) {
        ApiGatewayClient apis = account.client(ApiGatewayClient.builder());
        String api = apis.createRestApi(request -> request.name("command-region")).id();
        String root = apis.getResources(request -> request.restApiId(api)).items().getFirst().id();
        apis.putMethod(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .authorizationType("NONE"));
        apis.putIntegration(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .type(IntegrationType.AWS).integrationHttpMethod("POST").credentials(role)
                .uri("arn:aws:apigateway:" + region + ":ssm:action/SendCommand"));
        apis.putMethodResponse(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .statusCode("200"));
        apis.putIntegrationResponse(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .statusCode("200"));
        apis.createDeployment(request -> request.restApiId(api).stageName("dev"));
        return given().contentType("application/json").body(Map.of("DocumentName", "AWS-RunShellScript",
                        "InstanceIds", List.of(instance), "Parameters", Map.of("commands", List.of("true"))))
                .post(endpoint.resolve("/restapis/" + api + "/dev/_user_request_/"));
    }

    /** A role of API Gateway with {@code policy}. */
    private String role(String policy) {
        return account.role(IamTestPolicies.trustService("apigateway.amazonaws.com"), policy).arn();
    }

    /** An instance of {@code region} with a running container, in which every command fails. */
    private String instanceInContainer(Region region) {
        Ec2Client ec2 = account.client(Ec2Client.builder(), region);
        String instance = ec2.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                .instanceType("t3.micro").minCount(1).maxCount(1)).instances().getFirst().instanceId();
        ec2Service.findInstanceForAccount(account.id(), region.id(), instance).orElseThrow()
                .setDockerContainerId(CONTAINER);
        when(docker.execCreateCmd(CONTAINER)).thenThrow(new IllegalStateException("reached " + CONTAINER));
        return instance;
    }

    /** What lets a user run shell commands on {@code instance} in {@code region} alone. */
    private String grant(String region, String instance) {
        return allow("\"ssm:SendCommand\"", "arn:aws:ssm:" + region + "::document/AWS-RunShellScript",
                "arn:aws:ec2:" + region + ":" + account.id() + ":instance/" + instance);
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
        return RequestScopes.callAs(account.id(), region, () -> commands.getMessages(instance, "", 30).size());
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
