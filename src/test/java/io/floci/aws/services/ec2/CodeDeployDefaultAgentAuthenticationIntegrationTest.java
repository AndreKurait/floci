package io.floci.aws.services.ec2;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Uses real IMDS issuance and the SDK signer, with global signature validation disabled. */
@QuarkusTest
@TestProfile(CodeDeployDefaultAgentAuthenticationIntegrationTest.Profile.class)
class CodeDeployDefaultAgentAuthenticationIntegrationTest extends CodeDeployAgentContract {
    private static final String ACCOUNT = "246813579012";
    private static final String DEFAULT_SERVICE = "codedeploy-commands";
    private static final String DEFAULT_TARGET = "CodeDeployCommandService_v20141006.";

    public static class Profile extends IamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.auth.session-token-delimiters", ":,");
            return overrides;
        }
    }

    @Inject
    Clock iamClock;

    @Override
    String account() {
        return ACCOUNT;
    }

    @Override
    String service() {
        return DEFAULT_SERVICE;
    }

    @Override
    String target() {
        return DEFAULT_TARGET;
    }

    /** The default endpoint looks each key up in IAM, which has no record of the account's own. */
    @Override
    int accountKeyRefusal() {
        return 403;
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1", "cn-north-1"})
    void defaultInstanceCanCompleteItsCommandWithoutAgentIamPermissions(String region) throws Exception {
        Agent agent = agent(region);
        Work work = work(region, agent.arn(), "DownloadBundle");
        HttpResponse<String> poll = poll(agent);
        assertStatus(200, poll);
        assertEquals(work.identifier(), mapper.readTree(poll.body())
                .path("HostCommand").path("HostCommandIdentifier").asString());
        HttpResponse<String> specification = call(agent, "GetDeploymentSpecification",
                Map.of("HostIdentifier", agent.arn(), "DeploymentExecutionId", work.deployment()));
        assertStatus(200, specification);
        assertEquals("PKCS7/JSON", mapper.readTree(specification.body())
                .path("DeploymentSpecification").path("GenericEnvelope").path("Format").asString());
        assertStatus(200, call(agent, "PutHostCommandAcknowledgement",
                Map.of("HostCommandIdentifier", work.identifier())));
        assertStatus(200, call(agent, "PostHostCommandUpdate",
                Map.of("HostCommandIdentifier", work.identifier())));
        assertStatus(200, call(agent, "PutHostCommandComplete",
                Map.of("HostCommandIdentifier", work.identifier(), "CommandStatus", "Succeeded")));
        assertEquals("Succeeded", work.ticket().result().toCompletableFuture().join().status());
    }

    @Test
    void theSameInstanceIdInAnotherRegionDoesNotOwnItsCommands() throws Exception {
        Agent agent = allowedAgent();
        String other = agent.arn().replace(":us-east-1:", ":us-west-2:");
        work("us-west-2", other, "DownloadBundle");
        assertStatus(400, signed(agent.credentials(), "us-west-2", DEFAULT_SERVICE,
                DEFAULT_TARGET + "PollHostCommand", Map.of("HostIdentifier", other), Clock.systemUTC()));
    }

    @Test
    void anInstanceKeepsItsIdentityWithAnAdditionBehindItsToken() throws Exception {
        Agent agent = agent(REGION);
        work(REGION, agent.arn(), "DownloadBundle");
        AwsSessionCredentials issued = agent.credentials();
        assertStatus(200, signed(AwsSessionCredentials.create(issued.accessKeyId(), issued.secretAccessKey(),
                        issued.sessionToken() + ":extra"), REGION, DEFAULT_SERVICE, DEFAULT_TARGET + "PollHostCommand",
                Map.of("HostIdentifier", agent.arn()), Clock.systemUTC()));
    }

    @Test
    void retiringTheMetadataRegistrationRevokesDefaultAgentAccess() throws Exception {
        Agent agent = allowedAgent();
        work(REGION, agent.arn(), "DownloadBundle");
        agent.metadata().server().unregisterInstance(agent.instance());
        assertStatus(403, poll(agent));
    }

    @Test
    void anExpiredInstanceCredentialCannotReceiveCommands() throws Exception {
        Agent agent = agent(REGION);
        work(REGION, agent.arn(), "DownloadBundle");
        String accessKeyId = agent.credentials().accessKeyId();
        iam.ec2InstanceProfileSession(accessKeyId).orElseThrow()
                .setExpiration(iamClock.instant().minusSeconds(1));
        assertTrue(iam.ec2InstanceProfileSession(accessKeyId).isEmpty(),
                "the fixture must expire the session on IAM's injected clock");
        assertStatus(403, poll(agent));
    }

    @Test
    void secureCommandsStillRequireTheirOwnIamPermission() throws Exception {
        Agent agent = agent(REGION);
        work(REGION, agent.arn(), "DownloadBundle");
        String service = "codedeploy-commands-secure";
        String target = "CodeDeployCommandService.PollHostCommand";
        Map<String, String> request = Map.of("HostIdentifier", agent.arn());
        allow(agent, everything(DEFAULT_SERVICE));
        assertStatus(400, signed(agent.credentials(), REGION, service, target, request, Clock.systemUTC()));
        allow(agent, everything(service));
        assertStatus(200, signed(agent.credentials(), REGION, service, target, request, Clock.systemUTC()));
    }

    @Test
    void defaultAgentIdentityDoesNotGrantDeploymentManagement() throws Exception {
        Agent agent = agent(REGION);
        assertStatus(400, signed(agent.credentials(), REGION, DEFAULT_SERVICE,
                "CodeDeploy_20141006.ListApplications", Map.of(), Clock.systemUTC()));
    }
}
