package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StackSetServiceTest {

    private static final String SET = "ops-set";
    private static final String ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = "{\"Resources\":{}}";
    private static final Instant START = Instant.parse("2031-05-06T07:08:09Z");

    private ManualClock clock;
    private StackSetService service;

    @BeforeEach
    void setUp() {
        CloudFormationService cfnService = mock(CloudFormationService.class);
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
        service = new StackSetService(cfnService, new InMemoryStorageFactory("000000000000"), null,
                new RegionResolver("us-east-1", "000000000000"), clock);
        service.createStackSet(SET, TEMPLATE, null, null, null, "original");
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
}
