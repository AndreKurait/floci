package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.firehose.FirehoseKeyAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import io.floci.aws.testing.TestTime;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A schedule's execution role has to be one Scheduler can assume for the schedule's group, as on AWS: a create or
 * update that names another is refused before anything is stored. The question is {@link SchedulerExecutionRole}'s,
 * the one each delivery asks again; the roles and the groups they trust are scripted here.
 */
class SchedulerServiceRoleTrustTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP_ARN_PREFIX = "arn:aws:scheduler:" + REGION + ":" + ACCOUNT + ":schedule-group/";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/run";
    private static final String OTHER_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/other";
    private static final String NOT_ASSUMABLE =
            "The execution role you provide must allow AWS EventBridge Scheduler to assume the role.";

    /** The schedule groups, by ARN, each role's trust policy lets Scheduler in for; a role not here does not exist. */
    private final Map<String, Set<String>> trusted = new HashMap<>();
    private final InMemoryStorage<String, Schedule> schedules = new InMemoryStorage<>();
    private final TestTime time = TestTime.create();
    private final ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);

    private SchedulerService serviceEnforcing(boolean enforced) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(enforced);
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenAnswer(call -> trusted.getOrDefault(call.<String>getArgument(0), Set.of())
                        .contains(call.<String>getArgument(3)) ? Optional.empty() : Optional.of("does not trust"));
        SchedulerExecutionRole executionRole = new SchedulerExecutionRole(config,
                mock(RoleResourceAccessAuthorizer.class), serviceRoles, mock(SqsKeyAuthorizer.class),
                mock(SnsKeyAuthorizer.class), mock(FirehoseKeyAuthorizer.class), mock(KmsService.class));
        return new SchedulerService(new InMemoryStorage<>(), schedules,
                new RegionResolver(REGION, ACCOUNT), time.clock(), executionRole);
    }

    private static ScheduleRequest request(String name, String group, String expression, String roleArn) {
        ScheduleRequest request = new ScheduleRequest();
        request.setName(name);
        request.setGroupName(group);
        request.setScheduleExpression(expression);
        request.setFlexibleTimeWindow(new FlexibleTimeWindow("OFF", null));
        request.setTarget(new Target("arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":q", roleArn, null, null));
        return request;
    }

    private static void assertNotAssumable(AwsException refused) {
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(NOT_ASSUMABLE, refused.getMessage());
    }

    @Test
    void aCreateNamingARoleThatDoesNotExistIsRefusedAndStoresNothing() {
        SchedulerService service = serviceEnforcing(true);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createSchedule(request("nightly", null, "rate(1 hour)", ROLE), REGION));

        assertNotAssumable(refused);
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.getSchedule("nightly", null, REGION)).getErrorCode());
        assertEquals(0, service.listSchedules(null, null, null, REGION).size());
    }

    @Test
    void aCreateIsAcceptedOnceTheRoleTrustsSchedulerForTheGroup() {
        SchedulerService service = serviceEnforcing(true);
        trusted.put(ROLE, Set.of(GROUP_ARN_PREFIX + "default"));

        Schedule created = service.createSchedule(request("nightly", null, "rate(1 hour)", ROLE), REGION);

        assertEquals(ROLE, service.getSchedule("nightly", null, REGION).getTarget().getRoleArn());
        assertEquals("nightly", created.getName());
    }

    @Test
    void anUpdateToARoleSchedulerCannotAssumeIsRefusedAndChangesNothing() {
        SchedulerService service = serviceEnforcing(true);
        trusted.put(ROLE, Set.of(GROUP_ARN_PREFIX + "default"));
        Schedule created = service.createSchedule(request("nightly", null, "rate(1 hour)", ROLE), REGION);
        time.advance(Duration.ofMinutes(5));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.updateSchedule(request("nightly", null, "rate(2 hours)", OTHER_ROLE), REGION));

        assertNotAssumable(refused);
        Schedule kept = service.getSchedule("nightly", null, REGION);
        assertEquals(ROLE, kept.getTarget().getRoleArn());
        assertEquals("rate(1 hour)", kept.getScheduleExpression());
        assertEquals(created.getLastModificationDate(), kept.getLastModificationDate());
    }

    @Test
    void anUpdateKeepingARoleSchedulerCanAssumeIsAccepted() {
        SchedulerService service = serviceEnforcing(true);
        trusted.put(ROLE, Set.of(GROUP_ARN_PREFIX + "default"));
        trusted.put(OTHER_ROLE, Set.of(GROUP_ARN_PREFIX + "default"));
        service.createSchedule(request("nightly", null, "rate(1 hour)", ROLE), REGION);

        service.updateSchedule(request("nightly", null, "rate(2 hours)", OTHER_ROLE), REGION);

        Schedule updated = service.getSchedule("nightly", null, REGION);
        assertEquals(OTHER_ROLE, updated.getTarget().getRoleArn());
        assertEquals("rate(2 hours)", updated.getScheduleExpression());
    }

    @Test
    void anUpdateThatKeepsTheRoleIsNotAskedAboutItEvenWhenTheRoleWasDeleted() {
        SchedulerService service = serviceEnforcing(true);
        trusted.put(ROLE, Set.of(GROUP_ARN_PREFIX + "default"));
        service.createSchedule(request("nightly", null, "rate(1 hour)", ROLE), REGION);
        trusted.remove(ROLE);
        ScheduleRequest keeping = request("nightly", null, "rate(2 hours)", ROLE);
        keeping.setDescription("updated with the role gone");

        service.updateSchedule(keeping, REGION);

        Schedule updated = service.getSchedule("nightly", null, REGION);
        assertEquals("rate(2 hours)", updated.getScheduleExpression());
        assertEquals("updated with the role gone", updated.getDescription());
        assertEquals(ROLE, updated.getTarget().getRoleArn());
        assertNotAssumable(assertThrows(AwsException.class,
                () -> service.updateSchedule(request("nightly", null, "rate(3 hours)", OTHER_ROLE), REGION)));
    }

    @Test
    void anUpdateOfAStoredScheduleThatHasNoTargetIsAskedAboutTheRoleItNames() throws Exception {
        SchedulerService service = serviceEnforcing(true);
        schedules.put("schedule:" + REGION + ":default:legacy", JacksonConfig.jsonMapper().readValue("""
                {"name":"legacy","groupName":"default","state":"DISABLED",
                 "arn":"arn:aws:scheduler:us-east-1:000000000000:schedule/default/legacy"}
                """, Schedule.class));

        assertNotAssumable(assertThrows(AwsException.class,
                () -> service.updateSchedule(request("legacy", null, "rate(1 hour)", ROLE), REGION)));

        trusted.put(ROLE, Set.of(GROUP_ARN_PREFIX + "default"));
        service.updateSchedule(request("legacy", null, "rate(1 hour)", ROLE), REGION);
        assertEquals(ROLE, service.getSchedule("legacy", null, REGION).getTarget().getRoleArn());
    }

    // Catches: a stack that can neither pause nor put back a schedule made when a role of another account was taken.
    @Test
    void theUpdateTheStackUsesPutsAStoredScheduleWithARoleOfAnotherAccountBack() throws Exception {
        String foreign = "arn:aws:iam::111122223333:role/run";
        SchedulerService service = serviceEnforcing(true);
        schedules.put("schedule:" + REGION + ":default:legacy", JacksonConfig.jsonMapper().readValue("""
                {"name":"legacy","groupName":"default","state":"DISABLED","target":{"arn":"arn:t","roleArn":"%s"},
                 "arn":"arn:aws:scheduler:us-east-1:000000000000:schedule/default/legacy"}
                """.formatted(foreign), Schedule.class));
        ScheduleRequest request = request("legacy", null, "rate(1 hour)", foreign);

        assertEquals("Cross-account pass role is not allowed.", assertThrows(AwsException.class,
                () -> service.updateSchedule(request, REGION)).getMessage());

        service.updateScheduleWithoutRoleCheck(request, REGION);
        assertEquals("rate(1 hour)", service.getSchedule("legacy", null, REGION).getScheduleExpression());
    }

    @Test
    void theUpdateTheStackUsesToPutAScheduleBackDoesNotAskAboutARoleThatLostItsTrust() {
        SchedulerService service = serviceEnforcing(true);
        trusted.put(ROLE, Set.of(GROUP_ARN_PREFIX + "default"));
        trusted.put(OTHER_ROLE, Set.of(GROUP_ARN_PREFIX + "default"));
        service.createSchedule(request("nightly", null, "rate(1 hour)", ROLE), REGION);
        service.updateSchedule(request("nightly", null, "rate(2 hours)", OTHER_ROLE), REGION);
        trusted.remove(ROLE);
        ScheduleRequest putBack = request("nightly", null, "rate(1 hour)", ROLE);

        assertNotAssumable(assertThrows(AwsException.class, () -> service.updateSchedule(putBack, REGION)));
        assertEquals(OTHER_ROLE, service.getSchedule("nightly", null, REGION).getTarget().getRoleArn());

        service.updateScheduleWithoutRoleCheck(putBack, REGION);

        Schedule kept = service.getSchedule("nightly", null, REGION);
        assertEquals(ROLE, kept.getTarget().getRoleArn());
        assertEquals("rate(1 hour)", kept.getScheduleExpression());
    }

    @Test
    void aRoleTrustingTheDefaultGroupOnlyIsRefusedForAScheduleInANamedGroup() {
        SchedulerService service = serviceEnforcing(true);
        service.createScheduleGroup("team", Map.of(), REGION);
        Set<String> groups = new HashSet<>(Set.of(GROUP_ARN_PREFIX + "default"));
        trusted.put(ROLE, groups);

        service.createSchedule(request("in-default", null, "rate(1 hour)", ROLE), REGION);
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createSchedule(request("in-team", "team", "rate(1 hour)", ROLE), REGION));

        assertNotAssumable(refused);
        assertEquals(0, service.listSchedules("team", null, null, REGION).size());
        groups.add(GROUP_ARN_PREFIX + "team");
        service.createSchedule(request("in-team", "team", "rate(1 hour)", ROLE), REGION);
        assertEquals(1, service.listSchedules("team", null, null, REGION).size());
    }

    @Test
    void withIamEnforcementOffARoleThatDoesNotExistIsAcceptedWithoutBeingChecked() {
        SchedulerService service = serviceEnforcing(false);

        service.createSchedule(request("nightly", null, "rate(1 hour)", ROLE), REGION);
        service.updateSchedule(request("nightly", null, "rate(2 hours)", OTHER_ROLE), REGION);

        assertEquals(OTHER_ROLE, service.getSchedule("nightly", null, REGION).getTarget().getRoleArn());
        verifyNoInteractions(serviceRoles);
    }

    @Test
    void aServiceWithoutTheExecutionRoleItChecksWithIsNotBuilt() {
        assertThrows(NullPointerException.class, () -> new SchedulerService(new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT), null));
    }
}
