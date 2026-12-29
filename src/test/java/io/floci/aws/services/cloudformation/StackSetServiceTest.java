package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StackSetServiceTest {

    private static final String SET = "ops-set";
    private static final String ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = "{\"Resources\":{}}";
    private static final Instant START = Instant.parse("2031-05-06T07:08:09Z");

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory("000000000000");
    private CloudFormationService cfnService;
    private ManualClock clock;
    private StackSetService service;

    @BeforeEach
    void setUp() {
        cfnService = mock(CloudFormationService.class);
        when(cfnService.executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(cfnService.deleteStack(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(CompletableFuture.completedFuture(null));
        Stack created = new Stack();
        created.setStackName("StackSet-" + SET + "-" + ACCOUNT);
        created.setStackId("stack-id");
        created.setStatus("CREATE_COMPLETE");
        when(cfnService.describeStacks(anyString(), anyString())).thenReturn(List.of(created));

        clock = new ManualClock(START);
        service = start();
        service.createStackSet(SET, TEMPLATE, null, null, null, "original");
    }

    private StackSetService start() {
        StackSetService started = new StackSetService(cfnService, storage, null,
                new RegionResolver("us-east-1", "000000000000"), AllowingAuthorizers.allowStackRoles(),
                clock);
        started.endInterruptedOperations();
        return started;
    }

    @Test
    void anOperationAStoppedFlociLeftRunningFailsAtTheNextStartAndTheStackSetTakesNewOnes() {
        Stack deployed = new Stack();
        deployed.setStatus("CREATE_COMPLETE");
        when(cfnService.describeStacks(anyString(), anyString(), anyString())).thenReturn(List.of(deployed));
        String finished = service.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION)).getOperationId();
        Instant finishedAt = service.describeStackSetOperation(SET, finished).getEndTimestamp();
        // An Error passes the operation's own handling, so the operation stays as a kill leaves it.
        doThrow(new Killed()).when(cfnService)
                .executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean());
        assertThrows(Killed.class, () -> service.updateStackSet(SET, TEMPLATE, null, null, null, null,
                "killed", null, null, null));
        assertEquals("RUNNING", service.describeStackSetOperation(SET, "killed").getStatus());
        AccountAwareStorageBackend<StackSetOperation> stored = storage.create("cloudformation",
                "cloudformation-stackset-operations.json", new TypeReference<Map<String, StackSetOperation>>() {});
        StackSetOperation elsewhere = new StackSetOperation("elsewhere", "other-set", "CREATE");
        elsewhere.setStatus("RUNNING");
        stored.putForAccount(ACCOUNT, "eu-west-1/other-set:elsewhere", elsewhere);
        doReturn(CompletableFuture.completedFuture(null)).when(cfnService)
                .executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean());
        clock.advance(Duration.ofMinutes(5));

        StackSetService restarted = start();

        StackSetOperation killed = restarted.describeStackSetOperation(SET, "killed");
        assertEquals("FAILED", killed.getStatus());
        assertEquals(clock.instant(), killed.getEndTimestamp());
        StackSetOperation otherAccounts = stored.getForAccount(ACCOUNT, "eu-west-1/other-set:elsewhere").orElseThrow();
        assertEquals("FAILED", otherAccounts.getStatus());
        assertEquals(clock.instant(), otherAccounts.getEndTimestamp());
        StackSetOperation before = restarted.describeStackSetOperation(SET, finished);
        assertEquals("SUCCEEDED", before.getStatus());
        assertEquals(finishedAt, before.getEndTimestamp());
        assertEquals("SUCCEEDED", restarted.updateStackSet(SET, TEMPLATE, null, null, null, null).getStatus());
        assertEquals("SUCCEEDED",
                restarted.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), false).getStatus());
    }

    private static final class Killed extends Error {
    }

    @Test
    void aRefusedUpdateLeavesTheStackSetAndItsOperationsUntouched() {
        String otherTemplate = "{\"Resources\":{},\"Description\":\"changed\"}";

        AwsException refused = assertThrows(AwsException.class, () -> service.updateStackSet(
                SET, otherTemplate, null, null, null, "changed", null, Boolean.TRUE, null, null));

        assertEquals("InvalidOperationException", refused.getErrorCode());
        StackSet after = service.describeStackSet(SET);
        assertEquals(TEMPLATE, after.getTemplateBody());
        assertEquals("original", after.getDescription());
        assertThat(service.listStackSetOperations(SET), is(empty()));
    }

    @Test
    void aRoleLeftOutOfAnUpdateIsKeptAndOneGivenReplacesItAndRestoreRolesSetsBothAsGiven() {
        String administrator = "arn:aws:iam::" + ACCOUNT + ":role/Administrator";
        service.createStackSet("roles-set", TEMPLATE, null, null, null, null, "SELF_MANAGED", false, false, false,
                administrator, "FirstExecutor");

        service.updateStackSet("roles-set", null, null, null, null, "described");
        StackSet kept = service.describeStackSet("roles-set");
        assertEquals(administrator, kept.getAdministrationRoleArn());
        assertEquals("FirstExecutor", kept.getExecutionRoleName());

        service.updateStackSetResource("roles-set", TEMPLATE, null, null, null, null, null, null, null, null,
                "SecondExecutor");
        StackSet replaced = service.describeStackSet("roles-set");
        assertEquals(administrator, replaced.getAdministrationRoleArn());
        assertEquals("SecondExecutor", replaced.getExecutionRoleName());

        service.restoreRoles("roles-set", null, "FirstExecutor");
        StackSet restored = service.describeStackSet("roles-set");
        assertNull(restored.getAdministrationRoleArn());
        assertEquals("FirstExecutor", restored.getExecutionRoleName());
    }

    @Test
    void aRoleOutsideTheApiLengthsOrNameCharactersIsRefusedBeforeAnythingChanges() {
        for (String executionRole : List.of("", "x".repeat(65), "has space")) {
            AwsException refused = assertThrows(AwsException.class, () -> service.createStackSet("bad-roles", TEMPLATE,
                    null, null, null, null, "SELF_MANAGED", false, false, false, null, executionRole));
            assertEquals("ValidationError", refused.getErrorCode());
        }
        AwsException tooShort = assertThrows(AwsException.class, () -> service.createStackSet("bad-roles", TEMPLATE,
                null, null, null, null, "SELF_MANAGED", false, false, false, "arn:aws:iam::1:r", null));
        assertEquals("ValidationError", tooShort.getErrorCode());
        assertEquals("StackSetNotFoundException",
                assertThrows(AwsException.class, () -> service.describeStackSet("bad-roles")).getErrorCode());

        AwsException refusedUpdate = assertThrows(AwsException.class, () -> service.updateStackSet(SET, null, null,
                null, null, "changed", null, null, null, null, null, "has space"));
        assertEquals("ValidationError", refusedUpdate.getErrorCode());
        assertEquals("original", service.describeStackSet(SET).getDescription());
        assertThat(service.listStackSetOperations(SET), is(empty()));
    }

    @Test
    void deletingAStackSetRemovesItsOperations() {
        String operationId = "11111111-2222-3333-4444-555555555555";
        service.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION), List.of(), operationId);
        service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), false);
        service.deleteStackSet(SET);

        service.createStackSet(SET, TEMPLATE, null, null, null, null);

        assertThat(service.listStackSetOperations(SET), is(empty()));
        // The new stack set has never seen this operation id.
        StackSetOperation reused =
                service.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION), List.of(), operationId);
        assertEquals(operationId, reused.getOperationId());
    }

    @Test
    void operationTimestampsComeFromTheInjectedClock() {
        StackSetOperation create = service.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION));
        assertEquals(START, create.getCreationTimestamp());
        assertEquals(START, create.getEndTimestamp());

        clock.advance(Duration.ofSeconds(90));
        StackSetOperation update = service.updateStackSet(SET, null, null, null, null, "later");
        assertEquals(START.plusSeconds(90), update.getCreationTimestamp());
        assertEquals(START.plusSeconds(90), update.getEndTimestamp());

        clock.advance(Duration.ofSeconds(1));
        StackSetOperation delete = service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), false);
        assertEquals(START.plusSeconds(91), delete.getCreationTimestamp());
        assertEquals(START.plusSeconds(91), delete.getEndTimestamp());

        // Newest first, by the timeline the operations were stamped on.
        assertThat(service.listStackSetOperations(SET).stream().map(StackSetOperation::getAction).toList(),
                contains("DELETE", "UPDATE", "CREATE"));
    }

    private static StackSetOperationPreferences preferences() {
        StackSetOperationPreferences preferences = new StackSetOperationPreferences();
        preferences.setRegionConcurrencyType("SEQUENTIAL");
        preferences.setRegionOrder(List.of("us-west-2", "us-east-1"));
        preferences.setFailureToleranceCount(1);
        preferences.setMaxConcurrentPercentage(50);
        preferences.setConcurrencyMode("STRICT_FAILURE_TOLERANCE");
        return preferences;
    }

    private void assertKept(StackSetOperation started) {
        StackSetOperation described = service.describeStackSetOperation(SET, started.getOperationId());
        StackSetOperationPreferences kept = described.getOperationPreferences();
        assertEquals("SEQUENTIAL", kept.getRegionConcurrencyType());
        assertThat(kept.getRegionOrder(), contains("us-west-2", "us-east-1"));
        assertEquals(1, kept.getFailureToleranceCount());
        assertNull(kept.getFailureTolerancePercentage());
        assertNull(kept.getMaxConcurrentCount());
        assertEquals(50, kept.getMaxConcurrentPercentage());
        assertEquals("STRICT_FAILURE_TOLERANCE", kept.getConcurrencyMode());
    }

    @Test
    void everyKindOfOperationKeepsTheOperationPreferencesItWasStartedWith() {
        StackSetOperationPreferences given = preferences();

        StackSetOperation create = service.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION), List.of(), null,
                given);
        StackSetOperation update = service.updateStackSet(SET, null, null, null, null, "described", null, null, null,
                null, null, null, given, keys -> { });
        StackSetOperation delete = service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), List.of(),
                false, given);

        assertKept(create);
        assertKept(update);
        assertKept(delete);
        assertNotSame(given, create.getOperationPreferences());
        given.setFailureToleranceCount(9);
        assertEquals(1, service.describeStackSetOperation(SET, create.getOperationId())
                .getOperationPreferences().getFailureToleranceCount());
    }

    @Test
    void anOperationStartedWithoutPreferencesOrWithNoneSetReturnsNone() {
        StackSetOperation without = service.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION));
        StackSetOperation empty = service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), List.of(),
                false, new StackSetOperationPreferences());

        assertNull(service.describeStackSetOperation(SET, without.getOperationId()).getOperationPreferences());
        assertNull(service.describeStackSetOperation(SET, empty.getOperationId()).getOperationPreferences());
    }

    @Test
    void operationPreferencesOutsideTheApiAreRefusedBeforeAnOperationIsRecorded() {
        List<StackSetOperationPreferences> refused = new ArrayList<>();
        for (int which = 0; which < 12; which++) {
            StackSetOperationPreferences bad = new StackSetOperationPreferences();
            switch (which) {
                case 0 -> bad.setRegionConcurrencyType("SERIAL");
                case 1 -> bad.setConcurrencyMode("LENIENT");
                case 2 -> {
                    bad.setFailureToleranceCount(1);
                    bad.setFailureTolerancePercentage(10);
                }
                case 3 -> {
                    bad.setMaxConcurrentCount(1);
                    bad.setMaxConcurrentPercentage(10);
                }
                case 4 -> bad.setFailureToleranceCount(-1);
                case 5 -> bad.setFailureTolerancePercentage(101);
                case 6 -> bad.setMaxConcurrentCount(0);
                case 7 -> bad.setMaxConcurrentPercentage(0);
                case 8 -> bad.setMaxConcurrentPercentage(101);
                case 9 -> bad.setRegionOrder(List.of("us-east-1", "Not A Region"));
                case 10 -> bad.setRegionOrder(Collections.nCopies(129, REGION));
                default -> bad.setRegionOrder(Arrays.asList(REGION, null));
            }
            refused.add(bad);
        }
        for (StackSetOperationPreferences bad : refused) {
            for (AwsException error : List.of(
                    assertThrows(AwsException.class, () -> service.createStackInstances(SET, List.of(ACCOUNT),
                            List.of(REGION), List.of(), null, bad)),
                    assertThrows(AwsException.class, () -> service.updateStackSet(SET, null, null, null, null,
                            "changed", null, null, null, null, null, null, bad,
                            keys -> { })),
                    assertThrows(AwsException.class, () -> service.deleteStackInstances(SET, List.of(ACCOUNT),
                            List.of(REGION), List.of(), false, bad)))) {
                assertEquals("ValidationError", error.getErrorCode());
            }
        }
        assertEquals("original", service.describeStackSet(SET).getDescription());
        assertThat(service.listStackSetOperations(SET), is(empty()));
    }
}
