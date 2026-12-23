package io.floci.aws.services.eventbridge;

import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.DeadLetterConfig;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequestEntry;
import software.amazon.awssdk.services.eventbridge.model.Target;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement EventBridge sends an event it could not deliver to the target's dead-letter queue only when
 * the queue's policy allows {@code events.amazonaws.com} {@code sqs:SendMessage} for the rule, as the user guide's
 * "Granting permissions to the dead-letter queue" says, in the rule's account or another.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeDeadLetterQueuePermissionIntegrationTest {

    private static final String RULE_ACCOUNT = "161616161617";
    private static final String OTHER_ACCOUNT = "272727272728";
    private static final String REGION = "us-east-1";

    enum Case {
        DEAD_LETTER_QUEUE_WITH_NO_POLICY(RULE_ACCOUNT, null, false, false),
        DEAD_LETTER_QUEUE_POLICY_FOR_THE_RULE(RULE_ACCOUNT, "rule", false, true),
        DEAD_LETTER_QUEUE_POLICY_FOR_ANOTHER_RULE(RULE_ACCOUNT, "another-rule", false, false),
        ANOTHER_ACCOUNTS_DEAD_LETTER_QUEUE_WITH_NO_POLICY(OTHER_ACCOUNT, null, false, false),
        ANOTHER_ACCOUNTS_DEAD_LETTER_QUEUE_POLICY_FOR_THE_RULE(OTHER_ACCOUNT, "rule", false, true),
        DEAD_LETTER_QUEUE_OF_ANOTHER_PARTITION(RULE_ACCOUNT, "rule", true, false);

        final String queueAccount;
        final String grantedRule;
        final boolean otherPartition;
        final boolean deadLettered;

        Case(String queueAccount, String grantedRule, boolean otherPartition, boolean deadLettered) {
            this.queueAccount = queueAccount;
            this.grantedRule = grantedRule;
            this.otherPartition = otherPartition;
            this.deadLettered = deadLettered;
        }
    }

    @InjectSpy
    SqsService sqs;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @EnumSource(Case.class)
    void anUndeliveredEventGoesToTheDeadLetterQueueOnlyAsItsPolicyAllows(Case scenario) {
        String name = "eb-dlq-" + UUID.randomUUID().toString().substring(0, 8);
        String ruleArn = "arn:aws:events:" + REGION + ":" + RULE_ACCOUNT + ":rule/" + name;
        // A queue target whose policy does not allow EventBridge, so SQS answers the delivery as for a missing queue.
        String targetArn = queue(RULE_ACCOUNT, name, null);
        String queueArn = queue(scenario.queueAccount, name + "-dlq", scenario.grantedRule == null ? null
                : "rule".equals(scenario.grantedRule) ? ruleArn : ruleArn + "-" + scenario.grantedRule);
        // The same queue named in the aws-cn partition, which its policy, granting every resource, would allow.
        String deadLetterArn = scenario.otherPartition ? queueArn.replace("arn:aws:", "arn:aws-cn:") : queueArn;

        EventBridgeClient events = EventBridgeClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials(RULE_ACCOUNT)).build();
        cleanup.register(events::close);
        cleanup.register(() -> events.deleteRule(request -> request.name(name)));
        events.putRule(request -> request.name(name).eventPattern("{\"source\":[\"" + name + "\"]}"));
        cleanup.register(() -> events.removeTargets(request -> request.rule(name).ids("receiver")));
        events.putTargets(request -> request.rule(name).targets(Target.builder().id("receiver").arn(targetArn)
                .deadLetterConfig(DeadLetterConfig.builder().arn(deadLetterArn).build()).build()));
        events.putEvents(request -> request.entries(PutEventsRequestEntry.builder()
                .source(name).detailType("permission-check").detail("{}").build()));

        verify(sqs, never()).sendMessage(argThat(url -> url.endsWith("/" + name)), any(), isNull(), any(), isNull(),
                eq(REGION));
        ArgumentCaptor<Map<String, MessageAttributeValue>> attributes = ArgumentCaptor.captor();
        verify(sqs, times(scenario.deadLettered ? 1 : 0)).sendMessage(argThat(url -> url.endsWith("/" + name + "-dlq")),
                any(), isNull(), isNull(), isNull(), attributes.capture(), eq(REGION));
        if (scenario.deadLettered) {
            assertEquals("NO_RESOURCE", attributes.getValue().get("ERROR_CODE").getStringValue());
            assertEquals("The specified queue does not exist or you do not have access to it.",
                    attributes.getValue().get("ERROR_MESSAGE").getStringValue());
        }
    }

    /** Creates a queue in {@code account}, whose policy allows EventBridge for {@code grantedRuleArn} unless null. */
    private String queue(String account, String name, String grantedRuleArn) {
        SqsClient client = SqsClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(credentials(account)).build();
        cleanup.register(client::close);
        String url = client.createQueue(request -> request.queueName(name)).queueUrl();
        cleanup.register(() -> client.deleteQueue(request -> request.queueUrl(url)));
        String arn = "arn:aws:sqs:" + REGION + ":" + account + ":" + name;
        if (grantedRuleArn != null) {
            client.setQueueAttributes(request -> request.queueUrl(url).attributes(Map.of(QueueAttributeName.POLICY,
                    """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                      "Principal":{"Service":"events.amazonaws.com"},"Action":"sqs:SendMessage","Resource":"*",
                      "Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}""".formatted(grantedRuleArn))));
        }
        return arn;
    }

    private static StaticCredentialsProvider credentials(String account) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test"));
    }
}
