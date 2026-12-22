package io.floci.aws.services.appconfig;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionCode;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A function with the AWS AppConfig agent layer reads its deployed configuration from {@code localhost:2772} while
 * Floci serves TLS. The agent's relay then reaches Floci over HTTPS, verifying Floci's certificate against the CA
 * bundle every container is given, so a read proves the bundle is in the relay and that Floci's certificate names the
 * host the relay reaches it at.
 */
@QuarkusTest
@TestProfile(AppConfigAgentTlsDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class AppConfigAgentTlsDockerNightlyIntegrationTest {

    /**
     * {@link SelfSignedTlsProfile} with the listeners behind Floci's TLS proxy reading the PROXY protocol preface the
     * proxy opens each connection with, as they do whenever Floci serves TLS. The shared profile leaves it off, since
     * its classes reach those listeners directly; the relay reaches Floci through the proxy, as a function's SDK does,
     * and so do this class's own clients, on Floci's public port.
     */
    public static class Profile extends SelfSignedTlsProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(super.getConfigOverrides());
            settings.put("quarkus.http.proxy.use-proxy-protocol", "true");
            return settings;
        }
    }

    private static final String ACCOUNT = "000000000000";
    private static final String AGENT_LAYER = "arn:aws:lambda:us-east-1:027255383542:layer:AWS-AppConfig-Extension:356";

    @Inject
    DockerClient dockerClient;

    @ConfigProperty(name = "floci.port")
    int publicPort;

    @Test
    void aFunctionReadsItsConfigurationThroughTheAgentOverFlocisTls() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker is required for the AppConfig agent relay");
        String name = "agent-tls-" + UUID.randomUUID().toString().substring(0, 8);
        URI floci = URI.create("http://localhost:" + publicPort);
        try (AppConfigClient appConfig = AwsTestClients.create(AppConfigClient.builder(), ACCOUNT, Region.US_EAST_1,
                floci);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1, floci)) {
            deploy(appConfig, name);
            lambda.createFunction(request -> request.functionName(name)
                    .runtime(Runtime.NODEJS22_X).handler("index.handler")
                    .role("arn:aws:iam::" + ACCOUNT + ":role/lambda-role").timeout(20).layers(AGENT_LAYER)
                    .code(FunctionCode.builder().zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip("""
                            const http = require('http');
                            exports.handler = (event) => new Promise((resolve, reject) => {
                              http.get('http://localhost:2772/applications/' + event.application
                                  + '/environments/prod/configurations/settings', (response) => {
                                let body = '';
                                response.on('data', (chunk) => body += chunk);
                                response.on('end', () => resolve({status: response.statusCode, body}));
                              }).on('error', reject);
                            });
                            """))).build()));
            try {
                InvokeResponse response = lambda.invoke(request -> request.functionName(name)
                        .payload(SdkBytes.fromUtf8String("{\"application\":\"" + name + "\"}")));

                assertEquals(200, response.statusCode());
                assertEquals("{\"status\":200,\"body\":\"{\\\"limit\\\":7}\"}", mask(response.payload().asUtf8String()),
                        () -> mask(containerLogs(name)));
            } finally {
                lambda.deleteFunction(request -> request.functionName(name));
            }
        }
    }

    /** {@code text} with any agent token on a relayed path masked, so a failure prints none into the CI log. */
    private static String mask(String text) {
        return text.replaceAll("(/_floci/appconfig-agent/)[0-9a-f]{32}", "$1<token>");
    }

    /** The logs of the function's container and of every agent relay, which show where a read stopped. */
    private String containerLogs(String functionName) {
        StringBuilder out = new StringBuilder();
        for (Container container : dockerClient.listContainersCmd().withShowAll(true).exec()) {
            String names = String.join(",", container.getNames());
            if (names.contains(functionName) || names.contains("appconfig-agent-relay")) {
                out.append("\n== ").append(names).append('\n').append(logs(container.getId()));
            }
        }
        return out.toString();
    }

    private String logs(String containerId) {
        StringBuilder out = new StringBuilder();
        try {
            dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true)
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            out.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                        }
                    }).awaitCompletion(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            out.append("(could not read logs: ").append(e.getMessage()).append(')');
        }
        return out.toString();
    }

    private static void deploy(AppConfigClient client, String name) {
        String application = client.createApplication(request -> request.name(name)).id();
        String environment = client.createEnvironment(request -> request.applicationId(application).name("prod")).id();
        String strategy = client.createDeploymentStrategy(request -> request.name(name)
                .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0F)
                .growthType("LINEAR").replicateTo("NONE")).id();
        String profile = client.createConfigurationProfile(request -> request.applicationId(application)
                .name("settings").locationUri("hosted").type("AWS.Freeform")).id();
        int version = client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).contentType("application/json")
                .content(SdkBytes.fromString("{\"limit\":7}", StandardCharsets.UTF_8))).versionNumber();
        client.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion(Integer.toString(version))
                .deploymentStrategyId(strategy));
    }
}
