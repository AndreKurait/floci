package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AutoScalingLifecycleNotifierTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String GROUP_ARN = "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:"
            + "042cba90-ad2f-431c-9b4d-6d9055bcc9fb:autoScalingGroupName/my-asg";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/hook";
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:hooks";
    private static final String QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:hooks";
    private static final String QUEUE_URL = "http://localhost:4566/000000000000/hooks";
    private static final Instant NOW = Instant.parse("2021-01-19T00:35:52.359Z");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
    private final SqsService sqs = mock(SqsService.class);
    private final SnsService sns = mock(SnsService.class);
    private final SqsKeyAuthorizer queueKeys = mock(SqsKeyAuthorizer.class);
    private final SnsKeyAuthorizer topicKeys = mock(SnsKeyAuthorizer.class);
    private AutoScalingLifecycleNotifier notifier;

    @BeforeEach
    void setUp() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        when(queueKeys.roleProducerRefusal(anyString(), anyString())).thenReturn(Optional.empty());
        when(topicKeys.roleProducerRefusal(anyString(), anyString())).thenReturn(Optional.empty());
        notifier = notifier(serviceRoles, queueKeys, topicKeys);
    }

    @Test
    void anSnsTopicGetsTheTestNotificationAsTheKeyValueLinesTheUserGuideShows() {
        notifier.testNotification(GROUP_ARN, "my-asg", TOPIC_ARN, ROLE_ARN);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        String[] lines = message.getValue().split("\n");
        assertEquals(7, lines.length);
        assertEquals("Service: AWS Auto Scaling", lines[0]);
        assertEquals("Time: 2021-01-19T00:35:52.359Z", lines[1]);
        assertTrue(lines[2].startsWith("RequestId: "));
        assertEquals(lines[2].substring("RequestId: ".length()),
                UUID.fromString(lines[2].substring("RequestId: ".length())).toString());
        assertEquals("Event: autoscaling:TEST_NOTIFICATION", lines[3]);
        assertEquals("AccountId: 000000000000", lines[4]);
        assertEquals("AutoScalingGroupName: my-asg", lines[5]);
        assertEquals("AutoScalingGroupARN: " + GROUP_ARN, lines[6]);
        verifyNoInteractions(sqs);
    }

    @Test
    void anSqsQueueGetsTheTestNotificationAsAJsonObjectWithTheSameMembers() throws Exception {
        notifier.testNotification(GROUP_ARN, "my-asg", QUEUE_ARN, ROLE_ARN);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(sqs).sendMessage(eq(QUEUE_URL), body.capture(), isNull(), eq(REGION));
        JsonNode message = mapper.readTree(body.getValue());
        assertEquals(7, message.size());
        assertEquals("AWS Auto Scaling", message.path("Service").asText());
        assertEquals("2021-01-19T00:35:52.359Z", message.path("Time").asText());
        UUID.fromString(message.path("RequestId").asText());
        assertEquals("autoscaling:TEST_NOTIFICATION", message.path("Event").asText());
        assertEquals(ACCOUNT, message.path("AccountId").asText());
        assertEquals("my-asg", message.path("AutoScalingGroupName").asText());
        assertEquals(GROUP_ARN, message.path("AutoScalingGroupARN").asText());
        verifyNoInteractions(sns);
    }

    @Test
    void theRoleIsCheckedAsAutoScalingForTheGroupAndNeedsToPublishToATopic() {
        notifier.testNotification(GROUP_ARN, "my-asg", TOPIC_ARN, ROLE_ARN);

        verify(serviceRoles).refusal(ROLE_ARN, ACCOUNT, ServicePrincipals.of("autoscaling"), GROUP_ARN,
                List.of(new Permission("sns:Publish", TOPIC_ARN)));
        verify(topicKeys).roleProducerRefusal(ROLE_ARN, TOPIC_ARN);
    }

    @Test
    void theRoleNeedsToSendToAndFindAQueue() {
        notifier.testNotification(GROUP_ARN, "my-asg", QUEUE_ARN, ROLE_ARN);

        verify(serviceRoles).refusal(ROLE_ARN, ACCOUNT, ServicePrincipals.of("autoscaling"), GROUP_ARN,
                List.of(new Permission("sqs:SendMessage", QUEUE_ARN), new Permission("sqs:GetQueueUrl", QUEUE_ARN)));
        verify(queueKeys).roleProducerRefusal(ROLE_ARN, QUEUE_ARN);
    }

    @ParameterizedTest
    @ValueSource(strings = {TOPIC_ARN, QUEUE_ARN})
    void aRoleThatDoesNotTrustAutoScalingOrMayNotPublishRefusesAndSendsNothing(String target) {
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList())).thenReturn(
                Optional.of("The role " + ROLE_ARN + " does not trust autoscaling.amazonaws.com."));

        AwsException refused = assertThrows(AwsException.class,
                () -> notifier.testNotification(GROUP_ARN, "my-asg", target, ROLE_ARN));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Unable to publish test notification to the target " + target
                + ". Please check your target and role configuration. The role " + ROLE_ARN
                + " does not trust autoscaling.amazonaws.com.", refused.getMessage());
        verifyNoInteractions(sqs, sns, topicKeys, queueKeys);
    }

    @Test
    void aTopicKeyThatRefusesTheRoleRefusesAndSendsNothing() {
        when(topicKeys.roleProducerRefusal(ROLE_ARN, TOPIC_ARN)).thenReturn(Optional.of("key refuses"));

        AwsException refused = assertThrows(AwsException.class,
                () -> notifier.testNotification(GROUP_ARN, "my-asg", TOPIC_ARN, ROLE_ARN));

        assertTrue(refused.getMessage().endsWith("key refuses"));
        verifyNoInteractions(sns, sqs);
    }

    @Test
    void aQueueKeyThatRefusesTheRoleRefusesAndSendsNothing() {
        when(queueKeys.roleProducerRefusal(ROLE_ARN, QUEUE_ARN)).thenReturn(Optional.of("key refuses"));

        AwsException refused = assertThrows(AwsException.class,
                () -> notifier.testNotification(GROUP_ARN, "my-asg", QUEUE_ARN, ROLE_ARN));

        assertTrue(refused.getMessage().endsWith("key refuses"));
        verifyNoInteractions(sns, sqs);
    }

    @ParameterizedTest
    @ValueSource(strings = {TOPIC_ARN, QUEUE_ARN})
    void underEnforcementWithoutAnAuthorizerTheTargetIsRefusedNotSentTo(String target) {
        AutoScalingLifecycleNotifier withoutRoles = notifier(null, queueKeys, topicKeys);
        AutoScalingLifecycleNotifier withoutKeys = notifier(serviceRoles, null, null);

        assertTrue(assertThrows(AwsException.class,
                () -> withoutRoles.testNotification(GROUP_ARN, "my-asg", target, ROLE_ARN))
                .getMessage().endsWith("no role authorizer"));
        String missing = target.equals(QUEUE_ARN) ? "no queue key authorizer" : "no topic key authorizer";
        assertTrue(assertThrows(AwsException.class,
                () -> withoutKeys.testNotification(GROUP_ARN, "my-asg", target, ROLE_ARN))
                .getMessage().endsWith(missing));
        verifyNoInteractions(sns, sqs);
    }

    @Test
    void underEnforcementARoleIsRequired() {
        AwsException refused = assertThrows(AwsException.class,
                () -> notifier.testNotification(GROUP_ARN, "my-asg", TOPIC_ARN, null));

        assertTrue(refused.getMessage().endsWith("A role is required to send to the target."));
        verifyNoInteractions(sns, serviceRoles);
    }

    @Test
    void withoutEnforcementNothingIsCheckedAndTheTestStillSends() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        AutoScalingLifecycleNotifier unchecked = notifier(null, null, null);

        unchecked.testNotification(GROUP_ARN, "my-asg", TOPIC_ARN, null);
        unchecked.testNotification(GROUP_ARN, "my-asg", QUEUE_ARN, null);

        verify(sns).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
        verify(sqs).sendMessage(eq(QUEUE_URL), anyString(), isNull(), eq(REGION));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTargetInAnotherRegionIsRefusedWhetherOrNotIamIsEnforced(boolean enforced) {
        when(config.services().iam().enforcementEnabled()).thenReturn(enforced);

        AwsException refused = assertThrows(AwsException.class, () -> notifier.testNotification(GROUP_ARN, "my-asg",
                "arn:aws:sns:us-west-2:000000000000:hooks", ROLE_ARN));

        assertTrue(refused.getMessage().endsWith("The target must be in the Region of the Auto Scaling group."));
        verifyNoInteractions(sns, sqs);
    }

    @Test
    void aTargetThatFailsToTakeTheMessageRefusesWithWhatItAnswered() {
        when(sqs.sendMessage(anyString(), anyString(), isNull(), anyString())).thenThrow(new AwsException(
                "AWS.SimpleQueueService.NonExistentQueue", "The specified queue does not exist.", 400));

        AwsException refused = assertThrows(AwsException.class,
                () -> notifier.testNotification(GROUP_ARN, "my-asg", QUEUE_ARN, ROLE_ARN));

        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().endsWith("The specified queue does not exist."));
    }

    @Test
    void theMessageGoesToATargetOfAnotherPartitionInThatPartition() {
        String group = "arn:aws-cn:autoscaling:cn-north-1:000000000000:autoScalingGroup:"
                + "042cba90-ad2f-431c-9b4d-6d9055bcc9fb:autoScalingGroupName/my-asg";
        String topic = "arn:aws-cn:sns:cn-north-1:000000000000:hooks";

        notifier.testNotification(group, "my-asg", topic, "arn:aws-cn:iam::000000000000:role/hook");

        verify(serviceRoles).refusal("arn:aws-cn:iam::000000000000:role/hook", ACCOUNT,
                ServicePrincipals.of("autoscaling"), group, List.of(new Permission("sns:Publish", topic)));
        verify(sns).publish(eq(topic), isNull(), anyString(), isNull(), eq("cn-north-1"));
    }

    @Test
    void onlyAnSnsTopicOrAnSqsQueueIsATargetThatGetsNotifications() {
        assertTrue(AutoScalingLifecycleNotifier.delivers(TOPIC_ARN));
        assertTrue(AutoScalingLifecycleNotifier.delivers(QUEUE_ARN));
        assertTrue(AutoScalingLifecycleNotifier.delivers("arn:aws-cn:sqs:cn-north-1:000000000000:hooks"));
        assertFalse(AutoScalingLifecycleNotifier.delivers("arn:aws:lambda:us-east-1:000000000000:function:hook"));
        assertFalse(AutoScalingLifecycleNotifier.delivers("hooks"));
        assertFalse(AutoScalingLifecycleNotifier.delivers(""));
        assertFalse(AutoScalingLifecycleNotifier.delivers(null));
    }

    private AutoScalingLifecycleNotifier notifier(ServiceRoleAuthorizer roles, SqsKeyAuthorizer queues,
                                                  SnsKeyAuthorizer topics) {
        return new AutoScalingLifecycleNotifier(config, roles, sqs, sns, queues, topics, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }
}
