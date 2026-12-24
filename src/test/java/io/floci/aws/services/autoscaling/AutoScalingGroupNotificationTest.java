package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.iam.model.IamRole;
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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What a group sends to the topics of its notification configuration: the test notification when a topic is put, and
 * the launch, terminate and error events of an instance, as the group's service-linked role, whose permission to
 * publish comes from the guide and from the topic's key policy, and never with a failure for the scaling.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AutoScalingGroupNotificationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP_ARN = "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:"
            + "042cba90-ad2f-431c-9b4d-6d9055bcc9fb:autoScalingGroupName/my-asg";
    private static final String DEFAULT_ROLE_ARN = "arn:aws:iam::000000000000:role/aws-service-role/"
            + "autoscaling.amazonaws.com/AWSServiceRoleForAutoScaling";
    private static final String OWN_ROLE_ARN = "arn:aws:iam::000000000000:role/aws-service-role/"
            + "autoscaling.amazonaws.com/AWSServiceRoleForAutoScaling_mine";
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:scaling";
    private static final String OTHER_TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:audit";
    private static final String SENTINEL_ARN = "arn:aws:sns:us-east-1:000000000000:sentinel";
    private static final String QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:scaling";
    private static final Instant NOW = Instant.parse("2021-01-19T00:35:52.359Z");
    private static final Instant STARTED = Instant.parse("2021-01-19T00:35:40.123Z");
    private static final Instant ENDED = Instant.parse("2021-01-19T00:35:51.987Z");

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
        IamRole defaultRole = new IamRole();
        defaultRole.setArn(DEFAULT_ROLE_ARN);
        when(iam.ensureServiceLinkedRole(anyString(), isNull(), isNull())).thenReturn(defaultRole);
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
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
    void aTopicPutIntoTheConfigurationGetsTheTestNotificationAsTheKeyValueLinesTheGuideShows() {
        notifier.testTopic(GROUP_ARN, "my-asg", null, TOPIC_ARN);

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        String[] lines = message.getValue().split("\n");
        assertEquals(7, lines.length);
        assertEquals("Service: AWS Auto Scaling", lines[0]);
        assertEquals("Time: 2021-01-19T00:35:52.359Z", lines[1]);
        assertTrue(lines[2].startsWith("RequestId: "));
        assertEquals("Event: autoscaling:TEST_NOTIFICATION", lines[3]);
        assertEquals("AccountId: 000000000000", lines[4]);
        assertEquals("AutoScalingGroupName: my-asg", lines[5]);
        assertEquals("AutoScalingGroupARN: " + GROUP_ARN, lines[6]);
        verifyNoInteractions(sqs);
    }

    @Test
    void theLaunchOfAnInstanceGetsTheMessageTheGuideShowsInItsOrder() {
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch());

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        String[] lines = message.getValue().split("\n");
        assertEquals(19, lines.length);
        assertEquals("Service: AWS Auto Scaling", lines[0]);
        assertEquals("Time: 2021-01-19T00:35:51.987Z", lines[1]);
        assertEquals("RequestId: 4cf9a6ed-1a2b-4c3d-8e9f-0a1b2c3d4e5f", lines[2]);
        assertEquals("Event: autoscaling:EC2_INSTANCE_LAUNCH", lines[3]);
        assertEquals("AccountId: 000000000000", lines[4]);
        assertEquals("AutoScalingGroupName: my-asg", lines[5]);
        assertEquals("AutoScalingGroupARN: " + GROUP_ARN, lines[6]);
        assertEquals("ActivityId: 4cf9a6ed-1a2b-4c3d-8e9f-0a1b2c3d4e5f", lines[7]);
        assertEquals("Description: Launching a new EC2 instance: i-0123456789abcdef0", lines[8]);
        assertEquals("Cause: At 2021-01-19T00:35:40Z an instance was started in response to a difference between "
                + "desired and actual capacity.", lines[9]);
        assertEquals("StartTime: 2021-01-19T00:35:40.123Z", lines[10]);
        assertEquals("EndTime: 2021-01-19T00:35:51.987Z", lines[11]);
        assertEquals("StatusCode: InProgress", lines[12]);
        assertEquals("StatusMessage: ", lines[13]);
        assertEquals("Progress: 50", lines[14]);
        assertEquals("EC2InstanceId: i-0123456789abcdef0", lines[15]);
        assertEquals("Details: {\"Subnet ID\":\"subnet-0abc\",\"Availability Zone\":\"us-east-1a\"}", lines[16]);
        assertEquals("Origin: EC2", lines[17]);
        assertEquals("Destination: AutoScalingGroup", lines[18]);
    }

    @Test
    void theTerminationOfAnInstanceNamesTheGroupAsItsOrigin() {
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN),
                new AutoScalingLifecycleNotifier.Scaling(AutoScalingLifecycleNotifier.TERMINATE, "act-1",
                        "Terminating EC2 instance: i-1", "At 2021-01-19T00:35:40Z an instance was taken out of service.",
                        STARTED, ENDED, "InProgress", "", 50, "i-1", "subnet-0abc", "us-east-1a"));

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        assertTrue(message.getValue().contains("Event: autoscaling:EC2_INSTANCE_TERMINATE\n"));
        assertTrue(message.getValue().contains("Description: Terminating EC2 instance: i-1\n"));
        assertTrue(message.getValue().endsWith("Origin: AutoScalingGroup\nDestination: EC2"));
    }

    @Test
    void aFailureNamesItsEventAndTheReasonTheActivityGives() {
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN),
                new AutoScalingLifecycleNotifier.Scaling(AutoScalingLifecycleNotifier.LAUNCH_ERROR, "act-2",
                        "Launching a new EC2 instance.", "At 2021-01-19T00:35:40Z an instance was started.", STARTED,
                        ENDED, "Failed", "Not enough capacity.", 100, "", null, null));

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        assertTrue(message.getValue().contains("Event: autoscaling:EC2_INSTANCE_LAUNCH_ERROR\n"));
        assertTrue(message.getValue().contains("StatusCode: Failed\nStatusMessage: Not enough capacity.\n"
                + "Progress: 100\nEC2InstanceId: \nDetails: {}\n"));
    }

    @Test
    void everyTopicOfTheEventGetsItsOwnMessage() {
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN, OTHER_TOPIC_ARN), launch());

        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
        verify(sns, timeout(3000)).publish(eq(OTHER_TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
    }

    @Test
    void whenNoTopicTakesTheEventNothingIsQueuedOrSent() {
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(), launch());

        awaitSentinel();
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void theMessageGoesOutAsTheAccountsServiceLinkedRoleWhichAutoScalingMakesWhenItIsFirstNeeded() {
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch());

        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
        verify(iam).ensureServiceLinkedRole(ServicePrincipals.of("autoscaling"), null, null);
        ArgumentCaptor<List<Permission>> asked = permissions();
        verify(serviceRoles).refusal(eq(DEFAULT_ROLE_ARN), eq(ACCOUNT), eq(ServicePrincipals.of("autoscaling")),
                eq(GROUP_ARN), asked.capture());
        assertEquals(List.of(new Permission("sns:Publish", TOPIC_ARN)), asked.getValue());
        verify(topicKeys).roleProducerRefusal(DEFAULT_ROLE_ARN, TOPIC_ARN);
    }

    @Test
    void aGroupThatNamesTheDefaultRoleGetsTheSameRoleAsOneThatNamesNone() {
        notifier.scaling(GROUP_ARN, "my-asg", DEFAULT_ROLE_ARN, List.of(TOPIC_ARN), launch());

        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
        verify(iam).ensureServiceLinkedRole(ServicePrincipals.of("autoscaling"), null, null);
        verify(topicKeys).roleProducerRefusal(DEFAULT_ROLE_ARN, TOPIC_ARN);
    }

    @Test
    void aGroupWithAServiceLinkedRoleOfItsOwnSendsAsThatRole() {
        notifier.scaling(GROUP_ARN, "my-asg", OWN_ROLE_ARN, List.of(TOPIC_ARN), launch());

        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
        verifyNoInteractions(iam);
        verify(serviceRoles).refusal(eq(OWN_ROLE_ARN), eq(ACCOUNT), eq(ServicePrincipals.of("autoscaling")),
                eq(GROUP_ARN), anyList());
        verify(topicKeys).roleProducerRefusal(OWN_ROLE_ARN, TOPIC_ARN);
    }

    @Test
    void aRoleThatMayNotPublishLeavesTheTopicUntouchedAndFailsNothing() {
        when(serviceRoles.refusal(eq(DEFAULT_ROLE_ARN), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.of("The role is not allowed to publish."));

        assertDoesNotThrow(() -> notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch()));
        assertDoesNotThrow(() -> notifier.testTopic(GROUP_ARN, "my-asg", null, TOPIC_ARN));

        awaitSentinel();
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void aTopicWhoseKeyDoesNotAllowTheRoleIsNotPublishedTo() {
        when(topicKeys.roleProducerRefusal(DEFAULT_ROLE_ARN, TOPIC_ARN))
                .thenReturn(Optional.of("The key does not allow the role."));

        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch());

        awaitSentinel();
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void aTopicThatFailsThePublishDoesNotStopTheNextMessage() {
        doThrow(new AwsException("NotFound", "Topic does not exist", 404)).when(sns)
                .publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());

        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN, OTHER_TOPIC_ARN), launch());

        verify(sns, timeout(3000)).publish(eq(OTHER_TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
    }

    @Test
    void aRoleThatCannotBeMadeDoesNotStopTheNextMessage() {
        when(iam.ensureServiceLinkedRole(anyString(), isNull(), isNull())).thenThrow(new IllegalStateException("gone"));
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch());
        notifier.scaling(GROUP_ARN, "my-asg", OWN_ROLE_ARN, List.of(OTHER_TOPIC_ARN), launch());

        verify(sns, timeout(3000)).publish(eq(OTHER_TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void withoutEnforcementTheMessageIsSentWithoutLookingForARoleOrAKey() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch());

        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq(REGION));
        verifyNoInteractions(iam, serviceRoles, topicKeys);
    }

    @Test
    void aTopicInAnotherRegionIsPublishedToWhereItsArnSaysItIs() {
        String abroad = "arn:aws:sns:eu-west-1:000000000000:scaling";

        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(abroad), launch());

        verify(sns, timeout(3000)).publish(eq(abroad), isNull(), anyString(), isNull(), eq("eu-west-1"));
    }

    @Test
    void aTargetThatIsNotATopicIsNotSentTo() {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:f";
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(QUEUE_ARN, function), launch());

        awaitSentinel();
        verifyNoInteractions(sqs);
        verify(sns, never()).publish(eq(QUEUE_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void messagesLeaveInTheOrderTheyWereQueued() {
        notifier.testTopic(GROUP_ARN, "my-asg", null, TOPIC_ARN);
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch());

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000).times(2)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        assertTrue(message.getAllValues().get(0).contains("TEST_NOTIFICATION"));
        assertTrue(message.getAllValues().get(1).contains("EC2_INSTANCE_LAUNCH"));
    }

    @Test
    void aGroupWithoutAnArnFailsNothing() {
        assertDoesNotThrow(() -> notifier.testTopic(null, "my-asg", null, TOPIC_ARN));
        assertDoesNotThrow(() -> notifier.scaling(null, "my-asg", null, List.of(TOPIC_ARN), launch()));

        awaitSentinel();
        verify(sns, never()).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void theHooksOwnMessagesStillNeedTheirTargetInTheGroupsRegion() {
        String abroad = "arn:aws:sns:eu-west-1:000000000000:hooks";
        AutoScalingGroup group = new AutoScalingGroup();
        group.setAutoScalingGroupName("my-asg");
        group.setAutoScalingGroupArn(GROUP_ARN);
        LifecycleHook hook = new LifecycleHook();
        hook.setLifecycleHookName("abroad");
        hook.setLifecycleTransition("autoscaling:EC2_INSTANCE_LAUNCHING");
        hook.setNotificationTargetArn(abroad);
        hook.setRoleArn("arn:aws:iam::000000000000:role/hook");

        notifier.launching(group, hook, "i-1", "token", NOW);

        awaitSentinel();
        verify(sns, never()).publish(eq(abroad), isNull(), anyString(), isNull(), anyString());
    }

    @Test
    void theDetailsAreAJsonObjectWithTheSubnetAndTheZone() throws Exception {
        notifier.scaling(GROUP_ARN, "my-asg", null, List.of(TOPIC_ARN), launch());

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(3000)).publish(eq(TOPIC_ARN), isNull(), message.capture(), isNull(), eq(REGION));
        String details = message.getValue().lines().filter(line -> line.startsWith("Details: ")).findFirst().get()
                .substring("Details: ".length());
        JsonNode parsed = mapper.readTree(details);
        assertEquals("subnet-0abc", parsed.path("Subnet ID").asText());
        assertEquals("us-east-1a", parsed.path("Availability Zone").asText());
    }

    /** One worker sends in order, so once the sentinel has gone out everything queued before it has been handled. */
    private void awaitSentinel() {
        notifier.scaling(GROUP_ARN, "my-asg", OWN_ROLE_ARN, List.of(SENTINEL_ARN), launch());
        verify(sns, timeout(3000)).publish(eq(SENTINEL_ARN), isNull(), anyString(), isNull(), eq(REGION));
    }

    private static AutoScalingLifecycleNotifier.Scaling launch() {
        return new AutoScalingLifecycleNotifier.Scaling(AutoScalingLifecycleNotifier.LAUNCH,
                "4cf9a6ed-1a2b-4c3d-8e9f-0a1b2c3d4e5f", "Launching a new EC2 instance: i-0123456789abcdef0",
                "At 2021-01-19T00:35:40Z an instance was started in response to a difference between desired and "
                        + "actual capacity.", STARTED, ENDED, "InProgress", "", 50, "i-0123456789abcdef0",
                "subnet-0abc", "us-east-1a");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<List<Permission>> permissions() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(List.class);
    }
}
