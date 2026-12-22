package io.floci.aws.services.eventbridge;

import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequestEntry;
import software.amazon.awssdk.services.eventbridge.model.Target;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement EventBridge delivers to a rule's SQS queue or SNS topic target only as the EventBridge user
 * guide allows: through the queue or topic policy when the target names no execution role, or as the role it names.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeQueueTopicTargetPermissionIntegrationTest {

    private static final String RULE_ACCOUNT = "141414141415";
    private static final String OTHER_ACCOUNT = "252525252526";
    private static final String REGION = "us-east-1";
    private static final String EVENTS_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    enum Case {
        QUEUE_WITH_NO_POLICY("sqs", RULE_ACCOUNT, false, false, false),
        QUEUE_POLICY_FOR_THE_RULE("sqs", RULE_ACCOUNT, true, false, true),
        ANOTHER_ACCOUNTS_QUEUE_WITH_NO_POLICY("sqs", OTHER_ACCOUNT, false, false, false),
        QUEUE_THROUGH_A_ROLE_THAT_MAY_SEND("sqs", RULE_ACCOUNT, false, true, true),
        TOPIC_WITH_ITS_DEFAULT_POLICY("sns", RULE_ACCOUNT, false, false, false),
        TOPIC_POLICY_FOR_THE_RULE("sns", RULE_ACCOUNT, true, false, true);

        final String service;
        final String targetAccount;
        final boolean grant;
        final boolean role;
        final boolean delivered;

        Case(String service, String targetAccount, boolean grant, boolean role, boolean delivered) {
            this.service = service;
            this.targetAccount = targetAccount;
            this.grant = grant;
            this.role = role;
            this.delivered = delivered;
        }
    }

    @InjectSpy
    SqsService sqs;

    @InjectSpy
    SnsService sns;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @EnumSource(Case.class)
    void aQueueOrTopicTargetIsDeliveredToOnlyAsTheGuideAllows(Case scenario) {
        String name = "eb-target-" + UUID.randomUUID().toString().substring(0, 8);
        String ruleArn = "arn:aws:events:" + REGION + ":" + RULE_ACCOUNT + ":rule/" + name;
        String targetArn = "sqs".equals(scenario.service)
                ? queue(scenario.targetAccount, name, scenario.grant, ruleArn)
                : topic(scenario.targetAccount, name, scenario.grant, ruleArn);
        String roleArn = scenario.role ? EnforcementFixtures.createRole(cleanup, baseUri.getPort(), RULE_ACCOUNT, "/",
                name + "-target", EVENTS_TRUST, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sqs:SendMessage",
                  "Resource":"%s"}]}""".formatted(targetArn)) : null;

        EventBridgeClient events = EventBridgeClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials(RULE_ACCOUNT)).build();
        cleanup.register(events::close);
        cleanup.register(() -> events.deleteRule(request -> request.name(name)));
        events.putRule(request -> request.name(name).eventPattern("{\"source\":[\"" + name + "\"]}"));
        cleanup.register(() -> events.removeTargets(request -> request.rule(name).ids("receiver")));
        events.putTargets(request -> request.rule(name).targets(
                Target.builder().id("receiver").arn(targetArn).roleArn(roleArn).build()));
        events.putEvents(request -> request.entries(PutEventsRequestEntry.builder()
                .source(name).detailType("permission-check").detail("{}").build()));

        int expected = scenario.delivered ? 1 : 0;
        if ("sqs".equals(scenario.service)) {
            verify(sqs, times(expected)).sendMessage(argThat(url -> url.endsWith("/" + name)), any(), isNull(),
                    any(), isNull(), eq(REGION));
        } else {
            verify(sns, times(expected)).publish(eq(targetArn), isNull(), any(), eq("EventBridge"), eq(REGION));
        }
    }

    private String queue(String account, String name, boolean grant, String ruleArn) {
        SqsClient client = SqsClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials(account)).build();
        cleanup.register(client::close);
        String url = client.createQueue(request -> request.queueName(name)).queueUrl();
        cleanup.register(() -> client.deleteQueue(request -> request.queueUrl(url)));
        String arn = "arn:aws:sqs:" + REGION + ":" + account + ":" + name;
        if (grant) {
            client.setQueueAttributes(request -> request.queueUrl(url).attributes(Map.of(QueueAttributeName.POLICY,
                    grant(arn, "sqs:SendMessage", ruleArn))));
        }
        return arn;
    }

    private String topic(String account, String name, boolean grant, String ruleArn) {
        SnsClient client = SnsClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials(account)).build();
        cleanup.register(client::close);
        String arn = client.createTopic(request -> request.name(name)).topicArn();
        cleanup.register(() -> client.deleteTopic(request -> request.topicArn(arn)));
        if (grant) {
            client.setTopicAttributes(request -> request.topicArn(arn).attributeName("Policy")
                    .attributeValue(grant(arn, "sns:Publish", ruleArn)));
        }
        return arn;
    }

    /** The statement the user guide gives a queue or topic so EventBridge may deliver to it for one rule. */
    private static String grant(String resourceArn, String action, String ruleArn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"events.amazonaws.com"},"Action":"%s","Resource":"%s",
                  "Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}""".formatted(action, resourceArn, ruleArn);
    }

    private static StaticCredentialsProvider credentials(String account) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test"));
    }
}
