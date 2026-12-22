package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amp.model.ValidationException;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.OutputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement a workspace's alerts reach an Amazon SNS topic only where the topic's access policy grants
 * AMP's service principal the publish for that workspace, as the AMP user guide's topic policy does:
 * {@code aps.amazonaws.com} allowed {@code sns:Publish} with {@code aws:SourceArn} the workspace and
 * {@code aws:SourceAccount} its account. An always-firing alert, through the real Cortex, is refused while the policy
 * grants the account alone, and delivered to the topic's queue once it grants AMP.
 */
@QuarkusTest
@TestProfile(SidecarIamEnforcementProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class ApsAlertPublishIamEnforcementDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MESSAGE = "floci-amp-enforced-alert";
    /** A sigv4 secret_key line whose value is not the mask Alertmanager renders a secret with. */
    private static final Pattern UNMASKED_SECRET =
            Pattern.compile("secret_key: (?!<secret>)\\S+");

    /** The secret_key a definition Floci hands Cortex publishes with. */
    private static final Pattern HANDED_SECRET = Pattern.compile("secret_key: ['\"]?([^'\"\\s]+)");

    /** A warning or error line of Cortex's log, in JSON as Floci runs it or in logfmt. */
    private static final Pattern WARNING = Pattern.compile("level\"?[:=]\"?(warn|error)");

    /** The lines of Cortex's log a failure's message shows at most. */
    private static final int LOG_LINES = 60;

    @TestHTTPResource("/")
    URI endpoint;

    @InjectSpy
    CortexAdminClient cortexAdmin;

    @Inject
    DockerClient dockerClient;

    @Inject
    EmulatorConfig config;

    @BeforeAll
    static void requireCortex() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.cortex-image");
    }

    @Test
    @Timeout(300)
    void anAlertReachesTheTopicOnlyOnceItsPolicyGrantsAmpForTheWorkspace() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try (AmpClient amp = AwsTestClients.create(AmpClient.builder(), "test", "test", Region.US_EAST_1);
             SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", "test", Region.US_EAST_1)) {
            String workspaceId = amp.createWorkspace(request -> request.alias("enforced-" + suffix)).workspaceId();
            String workspaceArn = amp.describeWorkspace(request -> request.workspaceId(workspaceId)).workspace().arn();
            String topic = sns.createTopic(request -> request.name("amp-enforced-" + suffix)).topicArn();
            sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("Policy")
                    .attributeValue(accountOnly(topic)));
            String queueUrl = sqs.createQueue(request -> request.queueName("amp-enforced-" + suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            sqs.setQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributes(Map.of(QueueAttributeName.POLICY, snsMaySend(queueArn, topic))));
            sns.subscribe(request -> request.topicArn(topic).protocol("sqs").endpoint(queueArn)
                    .attributes(Map.of("RawMessageDelivery", "true")));
            amp.createRuleGroupsNamespace(request -> request.workspaceId(workspaceId).name("alerts")
                    .data(SdkBytes.fromUtf8String("""
                            groups:
                              - name: always
                                interval: 5s
                                rules:
                                  - alert: FlociEnforcedAlert
                                    expr: vector(1)
                            """)));
            amp.createAlertManagerDefinition(request -> request.workspaceId(workspaceId)
                    .data(SdkBytes.fromUtf8String("""
                            alertmanager_config: |
                              route:
                                receiver: sns
                                group_wait: 1s
                                group_interval: 1s
                                repeat_interval: 1h
                              receivers:
                                - name: sns
                                  sns_configs:
                                    - topic_arn: %s
                                      message: %s
                                      sigv4:
                                        region: us-east-1
                            """.formatted(topic, MESSAGE))));

            // The topic's policy grants the account alone, so AMP's publishes are refused and nothing arrives.
            assertTrue(received(sqs, queueUrl, Duration.ofSeconds(60)).stream()
                    .noneMatch(body -> body.contains(MESSAGE)), "an alert arrived before the topic granted AMP");

            sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("Policy")
                    .attributeValue(grantsAmp(topic, workspaceArn)));

            assertTrue(received(sqs, queueUrl, Duration.ofSeconds(120)).stream()
                    .anyMatch(body -> body.contains(MESSAGE)), () -> "no alert arrived once the topic granted AMP."
                    + " The Cortex container's warnings and errors, where Alertmanager logs a failed notification:\n"
                    + cortexWarnings());

            // Alertmanager's status, through Floci, shows its configuration with the publish key's secret masked.
            Response status = SignedRestRequests.send(endpoint,
                    AwsRequestSigner.signedAs("test", "test", "aps"), "GET",
                    "/workspaces/" + workspaceId + "/alertmanager/api/v2/status", null, null);
            assertEquals(200, status.statusCode(), status.asString());
            String configuration = status.jsonPath().getString("config.original");
            assertTrue(configuration.contains("secret_key: <secret>"), configuration);
            assertTrue(!UNMASKED_SECRET.matcher(configuration).find(), configuration);

            amp.deleteWorkspace(request -> request.workspaceId(workspaceId));
            sns.deleteTopic(request -> request.topicArn(topic));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    /**
     * Cortex runs a workspace's definition, so its logs, and the events Floci ships to the workspace's log group, are
     * where a publish key could leak: the minted secret appears in neither, while Cortex's publishes are refused by
     * the topic's policy, nor once Cortex refuses a definition Floci hands it.
     */
    @Test
    @Timeout(300)
    void theMintedSecretAppearsInNoCortexLogNorShippedEvent() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String logGroup = "/aws/vendedlogs/amp-enforced-" + suffix;
        try (AmpClient amp = AwsTestClients.create(AmpClient.builder(), "test", "test", Region.US_EAST_1);
             SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", "test", Region.US_EAST_1);
             CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test", "test",
                     Region.US_EAST_1)) {
            String workspaceId = amp.createWorkspace(request -> request.alias("logged-" + suffix)).workspaceId();
            logs.createLogGroup(request -> request.logGroupName(logGroup));
            amp.createLoggingConfiguration(request -> request.workspaceId(workspaceId)
                    .logGroupArn("arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + logGroup + ":*"));
            String topic = sns.createTopic(request -> request.name("amp-logged-" + suffix)).topicArn();
            sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("Policy")
                    .attributeValue(accountOnly(topic)));
            amp.createRuleGroupsNamespace(request -> request.workspaceId(workspaceId).name("alerts")
                    .data(SdkBytes.fromUtf8String("""
                            groups:
                              - name: always
                                interval: 5s
                                rules:
                                  - alert: FlociLoggedAlert
                                    expr: vector(1)
                            """)));
            String definition = """
                    alertmanager_config: |
                      route:
                        receiver: %s
                        group_wait: 1s
                        group_interval: 1s
                        repeat_interval: 1h
                      receivers:
                        - name: sns
                          sns_configs:
                            - topic_arn: %s
                              sigv4:
                                region: us-east-1
                    """;
            amp.createAlertManagerDefinition(request -> request.workspaceId(workspaceId)
                    .data(SdkBytes.fromUtf8String(definition.formatted("sns", topic))));
            // Cortex refuses a definition whose route names no receiver; Floci handed it one with a new key.
            assertThrows(ValidationException.class, () -> amp.putAlertManagerDefinition(request -> request
                    .workspaceId(workspaceId).data(SdkBytes.fromUtf8String(definition.formatted("nope", topic)))));

            ArgumentCaptor<String> handed = ArgumentCaptor.forClass(String.class);
            verify(cortexAdmin, atLeastOnce()).putAlertManagerDefinition(anyString(), anyString(), handed.capture());
            List<String> secrets = new ArrayList<>();
            for (String file : handed.getAllValues()) {
                Matcher secret = HANDED_SECRET.matcher(file);
                while (secret.find()) {
                    if (!"test".equals(secret.group(1))) {
                        secrets.add(secret.group(1));
                    }
                }
            }
            assertTrue(secrets.size() >= 2, "fewer minted secrets were handed to Cortex than written: "
                    + secrets.size());

            // Cortex's Alertmanager publishes, and the topic's policy refuses each publish, for a while.
            Thread.sleep(Duration.ofSeconds(45).toMillis());

            String containerLog = containerLog(ContainerStorageHelper.dockerName(config, "floci-cortex"));
            assertFalse(containerLog.isEmpty(), "the Cortex container's log could not be read");
            List<String> shipped = new ArrayList<>();
            for (String stream : List.of(workspaceId, workspaceId + "/queries")) {
                try {
                    logs.getLogEvents(request -> request.logGroupName(logGroup).logStreamName(stream)
                            .startFromHead(true)).events().stream().map(OutputLogEvent::message).forEach(shipped::add);
                } catch (ResourceNotFoundException noStream) {
                    // Nothing was shipped to it.
                }
            }
            for (String secret : secrets) {
                assertFalse(containerLog.contains(secret), "the Cortex container's log holds a minted secret");
                assertTrue(shipped.stream().noneMatch(event -> event.contains(secret)),
                        "an event shipped to the workspace's log group holds a minted secret");
            }

            amp.deleteWorkspace(request -> request.workspaceId(workspaceId));
            sns.deleteTopic(request -> request.topicArn(topic));
        }
    }

    /** The Cortex container's log as Docker holds it, both streams. */
    private String containerLog(String container) throws InterruptedException {
        StringBuilder out = new StringBuilder();
        dockerClient.logContainerCmd(container).withStdOut(true).withStdErr(true)
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        out.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }).awaitCompletion(30, TimeUnit.SECONDS);
        return out.toString();
    }

    /**
     * For a failure's message: the last {@value #LOG_LINES} warning and error lines of the Cortex container's log, or
     * its last lines when none is one, so a notification Alertmanager could not deliver shows why.
     */
    private String cortexWarnings() {
        String log;
        try {
            log = containerLog(ContainerStorageHelper.dockerName(config, "floci-cortex"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "(interrupted while reading the Cortex container's log)";
        } catch (RuntimeException e) {
            return "(the Cortex container's log could not be read: " + e.getMessage() + ")";
        }
        List<String> lines = log.lines().toList();
        List<String> warnings = lines.stream().filter(line -> WARNING.matcher(line).find()).toList();
        List<String> shown = warnings.isEmpty() ? lines : warnings;
        return String.join("\n", shown.subList(Math.max(0, shown.size() - LOG_LINES), shown.size()));
    }

    /** The bodies received from the queue within {@code wait}, stopping at the first that holds the alert. */
    private static List<String> received(SqsClient sqs, String queueUrl, Duration wait) {
        Instant end = Instant.now().plus(wait);
        List<String> bodies = new ArrayList<>();
        while (Instant.now().isBefore(end)) {
            for (Message message : sqs.receiveMessage(request -> request.queueUrl(queueUrl).waitTimeSeconds(5)
                    .maxNumberOfMessages(10)).messages()) {
                bodies.add(message.body());
            }
            if (bodies.stream().anyMatch(body -> body.contains(MESSAGE))) {
                break;
            }
        }
        return bodies;
    }

    private static String accountOnly(String topic) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sns:Publish","Resource":"%s"}]}"""
                .formatted(ACCOUNT, topic);
    }

    private static String grantsAmp(String topic, String workspaceArn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"aps.amazonaws.com"},"Action":["sns:Publish","sns:GetTopicAttributes"],
                "Resource":"%s","Condition":{"ArnEquals":{"aws:SourceArn":"%s"},
                "StringEquals":{"AWS:SourceAccount":"%s"}}}]}""".formatted(topic, workspaceArn, ACCOUNT);
    }

    private static String snsMaySend(String queueArn, String topic) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"sns.amazonaws.com"},"Action":"sqs:SendMessage","Resource":"%s",
                "Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}""".formatted(queueArn, topic);
    }
}
