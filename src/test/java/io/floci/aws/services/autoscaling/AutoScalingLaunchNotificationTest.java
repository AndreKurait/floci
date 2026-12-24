package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AutoScalingLaunchNotificationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP_ARN = "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:"
            + "042cba90-ad2f-431c-9b4d-6d9055bcc9fb:autoScalingGroupName/my-asg";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/hook";
    private static final String DENIED_ROLE_ARN = "arn:aws:iam::000000000000:role/denied";
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:hooks";
    private static final String QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:hooks";
    private static final String QUEUE_URL = "http://localhost:4566/000000000000/hooks";
    private static final String SENTINEL_ARN = "arn:aws:sns:us-east-1:000000000000:sentinel";
    private static final String LAUNCHING = "autoscaling:EC2_INSTANCE_LAUNCHING";
    private static final String TOKEN = "87654321-4321-4321-4321-210987654321";
    private static final Instant NOW = Instant.parse("2021-01-19T00:35:52.359Z");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
    private final IamService iam = mock(IamService.class);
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
        when(serviceRoles.refusal(eq(DENIED_ROLE_ARN), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.of("The role is not allowed to send."));
        when(queueKeys.roleProducerRefusal(anyString(), anyString())).thenReturn(Optional.empty());
        when(topicKeys.roleProducerRefusal(anyString(), anyString())).thenReturn(Optional.empty());
        notifier = new AutoScalingLifecycleNotifier(config, serviceRoles, iam, sqs, sns, queueKeys, topicKeys, mapper,
                Clock.fixed(NOW, ZoneOffset.UTC));
        notifier.start();
    }

    @AfterEach
    void tearDown() {
        notifier.stop();
    }

    @Test
    void anSnsTopicGetsTheLaunchingMessageAsTheKeyValueLinesTheUserGuideShows() {
        notifier.launching(group(GROUP_ARN), hook("my-hook", TOPIC_ARN, ROLE_ARN, "metadata"), "i-0123456789abcdef0",
                TOKEN, NOW);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        String[] lines = message.getValue().split("\n");
        assertEquals(12, lines.length);
        assertEquals("Service: AWS Auto Scaling", lines[0]);
        assertEquals("Time: 2021-01-19T00:35:52.359Z", lines[1]);
        assertTrue(lines[2].startsWith("RequestId: "));
        UUID.fromString(lines[2].substring("RequestId: ".length()));
        assertEquals("Origin: EC2", lines[3]);
        assertEquals("Destination: AutoScalingGroup", lines[4]);
        assertEquals("LifecycleActionToken: " + TOKEN, lines[5]);
        assertEquals("AccountId: 000000000000", lines[6]);
        assertEquals("AutoScalingGroupName: my-asg", lines[7]);
        assertEquals("LifecycleHookName: my-hook", lines[8]);
        assertEquals("EC2InstanceId: i-0123456789abcdef0", lines[9]);
        assertEquals("LifecycleTransition: autoscaling:EC2_INSTANCE_LAUNCHING", lines[10]);
        assertEquals("NotificationMetadata: metadata", lines[11]);
        verifyNoInteractions(sqs);
    }

    @Test
    void theNotificationMetadataIsLeftOutWhenTheHookHasNone() {
        notifier.launching(group(GROUP_ARN), hook("my-hook", TOPIC_ARN, ROLE_ARN, null), "i-0123456789abcdef0", TOKEN,
                NOW);
        notifier.launching(group(GROUP_ARN), hook("empty-hook", TOPIC_ARN, ROLE_ARN, ""), "i-0123456789abcdef0", TOKEN,
                NOW);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000).times(2)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        for (String sent : message.getAllValues()) {
            assertEquals(11, sent.split("\n").length);
            assertFalse(sent.contains("NotificationMetadata"));
        }
    }

    @Test
    void anSqsQueueGetsTheLaunchingMessageAsAJsonObjectWithTheSameMembers() throws Exception {
        notifier.launching(group(GROUP_ARN), hook("my-hook", QUEUE_ARN, ROLE_ARN, "metadata"), "i-0123456789abcdef0",
                TOKEN, NOW);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(sqs, timeout(3000)).sendMessage(eq(QUEUE_URL), body.capture(), isNull(), eq(REGION));
        JsonNode message = mapper.readTree(body.getValue());
        assertEquals(12, message.size());
        assertEquals("AWS Auto Scaling", message.path("Service").asText());
        assertEquals("2021-01-19T00:35:52.359Z", message.path("Time").asText());
        UUID.fromString(message.path("RequestId").asText());
        assertEquals("EC2", message.path("Origin").asText());
        assertEquals("AutoScalingGroup", message.path("Destination").asText());
        assertEquals(TOKEN, message.path("LifecycleActionToken").asText());
        assertEquals(ACCOUNT, message.path("AccountId").asText());
        assertEquals("my-asg", message.path("AutoScalingGroupName").asText());
        assertEquals("my-hook", message.path("LifecycleHookName").asText());
        assertEquals("i-0123456789abcdef0", message.path("EC2InstanceId").asText());
        assertEquals(LAUNCHING, message.path("LifecycleTransition").asText());
        assertEquals("metadata", message.path("NotificationMetadata").asText());
        verifyNoInteractions(sns);
    }

    @Test
    void theRoleIsCheckedAgainAsAutoScalingForTheGroupWhenTheMessageIsSent() {
        notifier.launching(group(GROUP_ARN), hook("my-hook", QUEUE_ARN, ROLE_ARN, null), "i-1", TOKEN, NOW);

        verify(sqs, timeout(3000)).sendMessage(eq(QUEUE_URL), anyString(), isNull(), eq(REGION));
        verify(serviceRoles).refusal(ROLE_ARN, ACCOUNT, ServicePrincipals.of("autoscaling"), GROUP_ARN,
                List.of(new ServiceRoleAuthorizer.Permission("sqs:SendMessage", QUEUE_ARN),
                        new ServiceRoleAuthorizer.Permission("sqs:GetQueueUrl", QUEUE_ARN)));
        verify(queueKeys).roleProducerRefusal(ROLE_ARN, QUEUE_ARN);
    }

    @Test
    void aRoleThatMayNotSendIsLoggedAndNothingIsSentToTheTarget() {
        notifier.launching(group(GROUP_ARN), hook("denied", TOPIC_ARN, DENIED_ROLE_ARN, null), "i-1", TOKEN, NOW);
        notifier.launching(group(GROUP_ARN), hook("denied-queue", QUEUE_ARN, DENIED_ROLE_ARN, null), "i-1", TOKEN,
                NOW);

        awaitSentinel();
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
        verifyNoInteractions(sqs);
    }

    @Test
    void aKeyThatRefusesTheRoleStopsTheMessage() {
        when(queueKeys.roleProducerRefusal(ROLE_ARN, QUEUE_ARN)).thenReturn(Optional.of("The key refuses the role."));
        when(topicKeys.roleProducerRefusal(ROLE_ARN, TOPIC_ARN)).thenReturn(Optional.of("The key refuses the role."));
        notifier.launching(group(GROUP_ARN), hook("queue-hook", QUEUE_ARN, ROLE_ARN, null), "i-1", TOKEN, NOW);
        notifier.launching(group(GROUP_ARN), hook("topic-hook", TOPIC_ARN, ROLE_ARN, null), "i-1", TOKEN, NOW);

        awaitSentinel();
        verifyNoInteractions(sqs);
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void aTargetThatFailsTheDeliveryDoesNotStopTheNextMessage() {
        doThrow(new AwsException("NotFound", "Topic does not exist", 404)).when(sns)
                .publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
        notifier.launching(group(GROUP_ARN), hook("gone", TOPIC_ARN, ROLE_ARN, null), "i-1", TOKEN, NOW);

        awaitSentinel();
        verify(sns).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
    }

    @Test
    void aTargetInAnotherRegionOfTheGroupIsNotSentTo() {
        String elsewhere = "arn:aws:sqs:eu-west-1:000000000000:hooks";
        notifier.launching(group(GROUP_ARN), hook("abroad", elsewhere, ROLE_ARN, null), "i-1", TOKEN, NOW);

        awaitSentinel();
        verifyNoInteractions(sqs);
    }

    @Test
    void withoutEnforcementTheMessageIsSentWithoutLookingAtTheRole() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        notifier.launching(group(GROUP_ARN), hook("my-hook", QUEUE_ARN, DENIED_ROLE_ARN, null), "i-1", TOKEN, NOW);

        verify(sqs, timeout(3000)).sendMessage(eq(QUEUE_URL), anyString(), isNull(), eq(REGION));
        verifyNoInteractions(serviceRoles, queueKeys);
    }

    @Test
    void aHookWithoutATargetOrWithAnotherKindOfTargetSendsNothing() {
        notifier.launching(group(GROUP_ARN), hook("none", null, ROLE_ARN, null), "i-1", TOKEN, NOW);
        notifier.launching(group(GROUP_ARN), hook("blank", "", ROLE_ARN, null), "i-1", TOKEN, NOW);
        notifier.launching(group(GROUP_ARN), hook("lambda",
                "arn:aws:lambda:us-east-1:000000000000:function:f", ROLE_ARN, null), "i-1", TOKEN, NOW);

        awaitSentinel();
        verifyNoInteractions(sqs);
        verify(sns, times(1)).publish(anyString(), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void aGroupWithoutAnArnDoesNotFailTheLaunch() {
        assertDoesNotThrow(() -> notifier.launching(group(null), hook("my-hook", TOPIC_ARN, ROLE_ARN, null), "i-1",
                TOKEN, NOW));

        awaitSentinel();
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void messagesLeaveInTheOrderTheyWereQueued() {
        notifier.launching(group(GROUP_ARN), hook("first", TOPIC_ARN, ROLE_ARN, null), "i-1", TOKEN, NOW);
        notifier.launching(group(GROUP_ARN), hook("second", TOPIC_ARN, ROLE_ARN, null), "i-2", TOKEN, NOW);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000).times(2)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        assertTrue(message.getAllValues().get(0).contains("LifecycleHookName: first"));
        assertTrue(message.getAllValues().get(1).contains("LifecycleHookName: second"));
    }

    /** One worker sends in order, so once the sentinel has gone out everything queued before it has been handled. */
    private void awaitSentinel() {
        notifier.launching(group(GROUP_ARN), hook("sentinel", SENTINEL_ARN, ROLE_ARN, null), "i-sentinel", TOKEN, NOW);
        verify(sns, timeout(3000)).publish(eq(SENTINEL_ARN), isNull(), anyString(), isNull(), eq(REGION));
    }

    private static AutoScalingGroup group(String arn) {
        AutoScalingGroup group = new AutoScalingGroup();
        group.setAutoScalingGroupName("my-asg");
        group.setAutoScalingGroupArn(arn);
        return group;
    }

    private static LifecycleHook hook(String name, String target, String role, String metadata) {
        LifecycleHook hook = new LifecycleHook();
        hook.setLifecycleHookName(name);
        hook.setAutoScalingGroupName("my-asg");
        hook.setLifecycleTransition(LAUNCHING);
        hook.setNotificationTargetArn(target);
        hook.setRoleArn(role);
        hook.setNotificationMetadata(metadata);
        return hook;
    }
}
