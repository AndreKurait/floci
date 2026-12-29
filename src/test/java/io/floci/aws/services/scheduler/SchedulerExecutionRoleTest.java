package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class SchedulerExecutionRoleTest {

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/run";
    private static final String QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:sealed";
    private static final String OTHER_QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:plain";
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:sealed";
    private static final String OTHER_TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:plain";
    private static final String DELIVERY_STREAM_ARN = "arn:aws:firehose:us-east-1:000000000000:deliverystream/orders";

    @Test
    void assumeRefusalNamesTheScheduleGroupInTheSchedulesPartition() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), serviceRoles,
                mock(SqsKeyAuthorizer.class), mock(SnsKeyAuthorizer.class), mock(FirehoseKeyAuthorizer.class),
                mock(KmsService.class));
        Target target = new Target();
        target.setRoleArn("arn:aws-cn:iam::000000000000:role/run");
        Schedule schedule = new Schedule();
        schedule.setArn("arn:aws-cn:scheduler:xx-custom-1:000000000000:schedule/team/nightly");
        schedule.setGroupName("team");
        schedule.setTarget(target);

        executionRole.assumeRefusal(schedule);

        verify(serviceRoles).refusal("arn:aws-cn:iam::000000000000:role/run", "000000000000",
                ServicePrincipals.of("scheduler"),
                "arn:aws-cn:scheduler:xx-custom-1:000000000000:schedule-group/team", List.of());
    }

    // Without the role authorizers, as ScheduleInvoker's non-CDI constructor builds it, a schedule under IAM
    // enforcement is refused outright, never run unchecked; with enforcement off nothing is checked.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void withoutRoleAuthorizersEnforcementRefusesTheSchedule(boolean enforced) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(enforced);
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config, null, null, null, null, null, null);
        Target target = new Target();
        target.setRoleArn("arn:aws:iam::000000000000:role/run");
        Schedule schedule = new Schedule();
        schedule.setArn("arn:aws:scheduler:us-east-1:000000000000:schedule/team/nightly");
        schedule.setGroupName("team");
        schedule.setTarget(target);

        Optional<String> expected = enforced ? Optional.of("no role authorizer") : Optional.empty();
        assertEquals(expected, executionRole.assumeRefusal(schedule));
        assertEquals(expected, executionRole.refusal(schedule, "ecs:RunTask",
                SentRequest.json(JsonNodeFactory.instance.objectNode()), "us-east-1"));
    }

    /**
     * A payload under a customer managed key is not delivered when nobody can say whether the role may decrypt it. A
     * key AWS KMS does not hold, which a schedule stored before its key was checked can name, stops it under IAM
     * enforcement alone; a disabled one always does.
     */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "true, false, none, none, no role authorizer",
            "true, true, none, none, none",
            "true, true, none, NotFoundException, NotFoundException",
            "false, true, none, NotFoundException, none",
            "false, false, Disabled, DisabledException, DisabledException",
            "true, true, Disabled, DisabledException, DisabledException"})
    void aPayloadIsReadOnlyWithAKeyTheRoleMayDecryptWith(boolean enforced, boolean authorizer, String state,
                                                         String error, String refusal) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(enforced);
        String key = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
        KmsService kms = mock(KmsService.class);
        when(kms.dataKeyRefusal(key, "000000000000", "us-east-1")).thenReturn(error == null ? Optional.empty()
                : Optional.of(new KmsService.KeyRefusal(state, new AwsException(error, error, 400))));
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.requestRefusal(anyString(), anyString(), any(SentRequest.class), anyString(), anyString(),
                anyString())).thenReturn(Optional.empty());
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config, authorizer ? roleAccess : null,
                mock(ServiceRoleAuthorizer.class), mock(SqsKeyAuthorizer.class), mock(SnsKeyAuthorizer.class),
                mock(FirehoseKeyAuthorizer.class), kms);
        Target target = new Target();
        target.setRoleArn("arn:aws:iam::000000000000:role/run");
        Schedule schedule = new Schedule();
        schedule.setArn("arn:aws:scheduler:us-east-1:000000000000:schedule/team/nightly");
        schedule.setTarget(target);

        assertEquals(Optional.empty(), executionRole.payloadRefusal(schedule));
        schedule.setKmsKeyArn(key);
        assertEquals(Optional.ofNullable(refusal),
                executionRole.payloadRefusal(schedule).map(AwsException::getMessage));
        if (enforced && authorizer) {
            ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
            verify(roleAccess).requestRefusal(eq(target.getRoleArn()), eq("kms:Decrypt"), request.capture(), eq("aws"),
                    eq("us-east-1"), eq("000000000000"));
            assertEquals("{\"EncryptionContext\":{\"aws:scheduler:schedule:arn\":\"" + schedule.getArn()
                    + "\"},\"KeyId\":\"" + key + "\"}", request.getValue().body().toString());
        }
    }

    @Test
    void refusalNamesTheSessionTheRoleIsAssumedIn() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        String roleArn = "arn:aws:iam::000000000000:role/run";
        String session = RoleResourceAccessAuthorizer.sessionArn(roleArn);
        when(roleAccess.requestRefusal(eq(roleArn), eq("sns:Publish"), any(SentRequest.class), anyString(),
                anyString(), anyString()))
                .thenReturn(Optional.of("User: " + session + " is not authorized to perform: sns:Publish"));
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config, roleAccess,
                mock(ServiceRoleAuthorizer.class), mock(SqsKeyAuthorizer.class),
                mock(SnsKeyAuthorizer.class), mock(FirehoseKeyAuthorizer.class),
                mock(KmsService.class));
        Target target = new Target();
        target.setRoleArn(roleArn);
        Schedule schedule = new Schedule();
        schedule.setArn("arn:aws:scheduler:us-east-1:000000000000:schedule/default/nightly");
        schedule.setTarget(target);

        String message = executionRole.refusal(schedule, "sns:Publish", new SentRequest(null, Map.of()), "us-east-1")
                .orElseThrow();

        assertTrue(message.matches(Pattern.quote("User: " + session + "/")
                + "[0-9a-f]{32} is not authorized to perform: sns:Publish"), message);
    }

    @Test
    void queueKeyRefusalAsksAboutTheExecutionRoleAndTheQueue() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        SqsKeyAuthorizer queueKeys = mock(SqsKeyAuthorizer.class);
        when(queueKeys.roleProducerRefusal(ROLE_ARN, QUEUE_ARN)).thenReturn(Optional.of("no key"));
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceRoleAuthorizer.class), queueKeys,
                mock(SnsKeyAuthorizer.class), mock(FirehoseKeyAuthorizer.class),
                mock(KmsService.class));

        assertEquals(Optional.of("no key"), executionRole.queueKeyRefusal(schedule(), QUEUE_ARN));
        assertEquals(Optional.empty(), executionRole.queueKeyRefusal(schedule(), OTHER_QUEUE_ARN));
    }

    @Test
    void topicKeyRefusalAsksAboutTheExecutionRoleAndTheTopic() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        SnsKeyAuthorizer topicKeys = mock(SnsKeyAuthorizer.class);
        when(topicKeys.roleProducerRefusal(ROLE_ARN, TOPIC_ARN)).thenReturn(Optional.of("no key"));
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceRoleAuthorizer.class),
                mock(SqsKeyAuthorizer.class), topicKeys, mock(FirehoseKeyAuthorizer.class),
                mock(KmsService.class));

        assertEquals(Optional.of("no key"), executionRole.topicKeyRefusal(schedule(), TOPIC_ARN));
        assertEquals(Optional.empty(), executionRole.topicKeyRefusal(schedule(), OTHER_TOPIC_ARN));
    }

    @Test
    void topicKeyRefusalWithEnforcementOffAsksNothing() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        SnsKeyAuthorizer topicKeys = mock(SnsKeyAuthorizer.class);
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceRoleAuthorizer.class),
                mock(SqsKeyAuthorizer.class), topicKeys, mock(FirehoseKeyAuthorizer.class),
                mock(KmsService.class));

        assertEquals(Optional.empty(), executionRole.topicKeyRefusal(schedule(), TOPIC_ARN));

        verifyNoInteractions(topicKeys,
                mock(KmsService.class));
    }

    @Test
    void topicKeyRefusalWithoutAKeyAuthorizerRefusesUnderEnforcement() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config, null, null, null, null, null, null);

        assertEquals(Optional.of("no topic key authorizer"), executionRole.topicKeyRefusal(schedule(), TOPIC_ARN));
    }

    // Catches: a record put into an encrypted Firehose stream without a check of the role on its key.
    @Test
    void deliveryStreamKeyRefusalAsksAboutTheExecutionRoleAndTheStream() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        FirehoseKeyAuthorizer keys = mock(FirehoseKeyAuthorizer.class);
        when(keys.roleRefusal(ROLE_ARN, "PutRecord", DELIVERY_STREAM_ARN)).thenReturn(Optional.of("no key"));
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceRoleAuthorizer.class),
                mock(SqsKeyAuthorizer.class), mock(SnsKeyAuthorizer.class), keys, mock(KmsService.class));

        assertEquals(Optional.of("no key"), executionRole.deliveryStreamKeyRefusal(schedule(), DELIVERY_STREAM_ARN));
        assertEquals(Optional.empty(), executionRole.deliveryStreamKeyRefusal(schedule(), DELIVERY_STREAM_ARN + "-2"));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals(Optional.empty(), executionRole.deliveryStreamKeyRefusal(schedule(), DELIVERY_STREAM_ARN));
    }

    @Test
    void deliveryStreamKeyRefusalWithoutAKeyAuthorizerRefusesUnderEnforcement() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config, null, null, null, null, null, null);

        assertEquals(Optional.of("no delivery stream key authorizer"),
                executionRole.deliveryStreamKeyRefusal(schedule(), DELIVERY_STREAM_ARN));
    }

    @Test
    void queueKeyRefusalWithEnforcementOffAsksNothing() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        SqsKeyAuthorizer queueKeys = mock(SqsKeyAuthorizer.class);
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceRoleAuthorizer.class), queueKeys,
                mock(SnsKeyAuthorizer.class), mock(FirehoseKeyAuthorizer.class),
                mock(KmsService.class));

        assertEquals(Optional.empty(), executionRole.queueKeyRefusal(schedule(), QUEUE_ARN));

        verifyNoInteractions(queueKeys);
    }

    @Test
    void queueKeyRefusalWithoutAKeyAuthorizerRefusesUnderEnforcement() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config, null, null, null, null, null, null);

        assertEquals(Optional.of("no queue key authorizer"), executionRole.queueKeyRefusal(schedule(), QUEUE_ARN));
    }

    private static Schedule schedule() {
        Target target = new Target();
        target.setRoleArn(ROLE_ARN);
        Schedule schedule = new Schedule();
        schedule.setArn("arn:aws:scheduler:us-east-1:000000000000:schedule/default/nightly");
        schedule.setTarget(target);
        return schedule;
    }
}
