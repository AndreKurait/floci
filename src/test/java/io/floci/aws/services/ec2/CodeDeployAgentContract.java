package io.floci.aws.services.ec2;

import io.floci.aws.services.codedeploy.CodeDeployAgentCommands;
import jakarta.inject.Inject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What both endpoints of the CodeDeploy agent keep to under IAM enforcement: whatever IAM allows, a call reads and
 * answers only the commands of the instance whose instance-profile credential signed it.
 */
abstract class CodeDeployAgentContract extends InstanceAgentFixture {
    static final String REGION = "us-east-1";

    @Inject
    CodeDeployAgentCommands commands;

    abstract String service();

    abstract String target();

    /** How the endpoint refuses the account's own key, which is no host's on either. */
    abstract int accountKeyRefusal();

    record Work(String deployment, String identifier, CodeDeployAgentCommands.Ticket ticket) {}

    /** An agent whose role may do everything the endpoint has. */
    Agent allowedAgent() throws Exception {
        Agent agent = agent(REGION);
        allow(agent, everything(service()));
        return agent;
    }

    static String everything(String service) {
        return statement("Allow", service + ":*", "*");
    }

    /** The command {@code name} that waits for {@code host}. */
    Work work(String region, String host, String name) {
        String deployment = "d-" + UUID.randomUUID();
        CodeDeployAgentCommands.Session session = commands.open(account(), region, deployment, deployment,
                List.of(host), Map.of("DeploymentId", deployment));
        cleanup.register(() -> commands.close(session));
        CodeDeployAgentCommands.Ticket ticket = commands.enqueue(session, host, name);
        return new Work(deployment, waiting(region, host), ticket);
    }

    private String waiting(String region, String host) {
        return (String) ((Map<?, ?>) commands.poll(account(), region, host).get("HostCommand"))
                .get("HostCommandIdentifier");
    }

    HttpResponse<String> call(Agent agent, String action, Map<String, ?> request) throws Exception {
        return signed(agent.credentials(), agent.region(), service(), target() + action, request, Clock.systemUTC());
    }

    HttpResponse<String> poll(Agent agent) throws Exception {
        return call(agent, "PollHostCommand", Map.of("HostIdentifier", agent.arn()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PollHostCommand", "GetDeploymentSpecification",
            "PutHostCommandAcknowledgement", "PostHostCommandUpdate", "PutHostCommandComplete"})
    void anAgentCannotReachAnotherHostsCommands(String action) throws Exception {
        Agent agent = allowedAgent();
        String other = agent.arn() + "0";
        Work work = work(REGION, other, "DownloadBundle");
        Map<String, String> request = switch (action) {
            case "PollHostCommand" -> Map.of("HostIdentifier", other);
            case "GetDeploymentSpecification" -> Map.of(
                    "HostIdentifier", other, "DeploymentExecutionId", work.deployment());
            case "PutHostCommandComplete" -> Map.of(
                    "HostCommandIdentifier", work.identifier(), "CommandStatus", "Succeeded");
            default -> Map.of("HostCommandIdentifier", work.identifier());
        };
        if ("PutHostCommandComplete".equals(action)) {
            commands.acknowledge(account(), REGION, work.identifier());
        }

        HttpResponse<String> response = call(agent, action, request);

        assertStatus(400, response);
        assertTrue(response.body().contains("AccessDeniedException"), response.body());
        assertFalse(work.ticket().result().toCompletableFuture().isDone());
    }

    /** Whatever IAM allows them, no other caller is a host. */
    @ParameterizedTest
    @ValueSource(strings = {"iam-user", "named-role-session", "account-root", "instance-identity-role"})
    void onlyTheInstanceProfileCredentialCanUseTheCommands(String caller) throws Exception {
        Agent agent = allowedAgent();
        Work work = work(REGION, agent.arn(), "DownloadBundle");
        AwsCredentials credentials = switch (caller) {
            case "iam-user" -> user(agent, everything(service()));
            case "named-role-session" -> {
                try (StsClient sts = StsClient.builder().endpointOverride(endpoint)
                        .region(Region.of(REGION)).credentialsProvider(root()).build()) {
                    Credentials session = sts.assumeRole(request -> request.roleArn(agent.roleArn())
                            .roleSessionName(agent.id())).credentials();
                    yield AwsSessionCredentials.create(
                            session.accessKeyId(), session.secretAccessKey(), session.sessionToken());
                }
            }
            case "account-root" -> AwsBasicCredentials.create(account(), "test");
            default -> issued(agent.metadata(), INSTANCE_IDENTITY);
        };

        int refusal = "account-root".equals(caller) ? accountKeyRefusal() : 400;
        assertStatus(refusal, signed(credentials, REGION, service(), target() + "PollHostCommand",
                Map.of("HostIdentifier", agent.arn()), Clock.systemUTC()));
        assertEquals(work.identifier(), waiting(REGION, agent.arn()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-secret", "missing-token", "wrong-token", "expired-signature", "wrong-scope"})
    void authenticationChecksTheSignatureAndSessionEvenWithoutGlobalValidation(String fault) throws Exception {
        Agent agent = allowedAgent();
        work(REGION, agent.arn(), "DownloadBundle");
        AwsSessionCredentials issued = agent.credentials();
        AwsCredentials credentials = switch (fault) {
            case "wrong-secret" -> AwsSessionCredentials.create(
                    issued.accessKeyId(), "wrong-secret", issued.sessionToken());
            case "missing-token" -> AwsBasicCredentials.create(issued.accessKeyId(), issued.secretAccessKey());
            case "wrong-token" -> AwsSessionCredentials.create(
                    issued.accessKeyId(), issued.secretAccessKey(), "wrong-token");
            default -> issued;
        };
        Clock clock = "expired-signature".equals(fault)
                ? Clock.fixed(Instant.now().minusSeconds(3600), ZoneOffset.UTC) : Clock.systemUTC();

        assertStatus(403, signed(credentials, REGION, "wrong-scope".equals(fault) ? "sts" : service(),
                target() + "PollHostCommand", Map.of("HostIdentifier", agent.arn()), clock));
    }
}
