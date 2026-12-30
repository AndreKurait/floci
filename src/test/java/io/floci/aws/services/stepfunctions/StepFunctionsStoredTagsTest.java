package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.MapRun;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import io.floci.aws.services.stepfunctions.model.StateMachineVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class StepFunctionsStoredTagsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEFINITION = "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/sfn";

    private AccountAwareStorageBackend<Execution> executionStore;
    private StepFunctionsService service;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        executionStore = AccountAwareStorageBackend.inMemory(ACCOUNT);
        doReturn(AccountAwareStorageBackend.<StateMachine>inMemory(ACCOUNT))
                .doReturn(executionStore)
                .doReturn(AccountAwareStorageBackend.<Activity>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<MapRun>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<StateMachineAlias>inMemory(ACCOUNT))
                .when(factory).create(anyString(), anyString(), any());
        service = new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), null, JacksonConfig.jsonMapper(),
                mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class),
                mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class), Clock.systemUTC());
    }

    /** A state machine and an activity are there tagged or not; of an untagged version and an alias nothing says. */
    @Test
    void aStateMachineAndAnActivityAreHeldWithTagsAndWithout() {
        String machine = service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of())
                .getStateMachineArn();
        String activity = service.createActivity("work", REGION, Map.of()).getActivityArn();
        for (String held : List.of(machine, activity)) {
            assertEquals(Optional.of(true), service.holds(held));
            assertEquals(Optional.of(false), service.holds(held + "-absent"));
            assertEquals(Optional.of(false), service.holds(held.replace(ACCOUNT, "111111111111")));
        }
        for (String other : List.of(machine + ":live", machine + ":7", "arn:aws:sqs:us-east-1:000000000000:orders")) {
            assertEquals(Optional.empty(), service.holds(other));
        }
    }

    @Test
    void aStateMachinesVersionsAndExecutionsHaveItsTagsAndAnAliasNone() {
        StateMachine machine = service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION,
                Map.of("team", "data"));
        String arn = machine.getStateMachineArn();
        StateMachineVersion version = service.publishStateMachineVersion(arn, null, null);
        service.createStateMachineAlias("live", null,
                List.of(new RoutingConfiguration(version.getStateMachineVersionArn(), 100)));
        Execution execution = new Execution();
        execution.setExecutionArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":execution:orders:run-1");
        execution.setStateMachineArn(arn);
        execution.setStateMachineIncarnationId(machine.getIncarnationId());
        executionStore.put(execution.getExecutionArn(), execution);

        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of("team", "data"), service.storedTags(version.getStateMachineVersionArn()));
        assertEquals(Map.of("team", "data"), service.storedTags(execution.getExecutionArn()));
        assertEquals(Map.of(), service.storedTags(arn + ":live"));
        assertEquals(Map.of(), service.storedTags(arn + ":7"));
        assertEquals(Map.of(), service.storedTags(execution.getExecutionArn().replace("run-1", "run-2")));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT, "111111111111")));
        assertEquals(Map.of(), service.storedTags(arn.replace(REGION, "us-west-2")));

        service.tagResource(arn, Map.of("stage", "prod"));
        service.untagResource(arn, List.of("team"));

        assertEquals(Map.of("stage", "prod"), service.storedTags(version.getStateMachineVersionArn()));
    }

    // Catches: the execution of a deleted state machine takes the tags of one made again under its name.
    @Test
    void anExecutionHasTheTagsOfTheStateMachineThatRanItAndNoneOnceItIsDeletedOrMadeAgain() {
        StateMachine machine = service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION,
                Map.of("team", "data"));
        Execution execution = new Execution();
        execution.setExecutionArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":execution:orders:run-1");
        execution.setStateMachineArn(machine.getStateMachineArn());
        execution.setStateMachineIncarnationId(machine.getIncarnationId());
        executionStore.put(execution.getExecutionArn(), execution);

        assertEquals(Map.of("team", "data"), service.storedTags(execution.getExecutionArn()));

        service.deleteStateMachine(machine.getStateMachineArn());

        assertEquals(Map.of(), service.storedTags(execution.getExecutionArn()));

        service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of("team", "other"));

        assertEquals(Map.of(), service.storedTags(execution.getExecutionArn()));
    }

    // Catches: the child of a deleted state machine stays readable, and one made again under its name lends it its tags.
    @Test
    void aChildOfAMapHasTheTagsOfTheStateMachineThatRanItAndNoneOnceItIsDeletedOrMadeAgain() {
        StateMachine machine = service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION,
                Map.of("team", "data"));
        String mapRun = "arn:aws:states:" + REGION + ":" + ACCOUNT + ":mapRun:orders/fan:run-1";
        Execution child = new Execution();
        child.setExecutionArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":execution:orders/fan:child-1");
        child.setStateMachineArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:orders/fan");
        child.setName("child-1");
        child.setStatus("RUNNING");
        child.setMapRunArn(mapRun);
        service.openMapRunChildren(mapRun);
        service.startMapRunChild(mapRun, child, machine, false);

        assertEquals(Map.of("team", "data"), service.storedTags(child.getExecutionArn()));
        assertEquals(child.getExecutionArn(), service.describeExecution(child.getExecutionArn()).getExecutionArn());
        assertEquals(child.getExecutionArn(), service.describeExecutionForApi(child.getExecutionArn())
                .getExecutionArn());

        service.deleteStateMachine(machine.getStateMachineArn());

        assertEquals(Map.of(), service.storedTags(child.getExecutionArn()));
        assertThrows(AwsException.class, () -> service.describeExecution(child.getExecutionArn()));

        service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of("team", "other"));

        assertEquals(Map.of(), service.storedTags(child.getExecutionArn()));
        assertThrows(AwsException.class, () -> service.describeExecution(child.getExecutionArn()));
        assertThrows(AwsException.class, () -> service.describeExecutionForApi(child.getExecutionArn()));
    }

    @Test
    void anActivityHasItsOwnTagsAndTaggingPutsANewMapInPlaceOfTheHeldOne() {
        String arn = service.createActivity("worker", REGION, Map.of("team", "data")).getActivityArn();
        Map<String, String> held = service.listTags(arn);

        service.tagResource(arn, Map.of("stage", "prod"));
        service.untagResource(arn, List.of("team"));

        assertEquals(Map.of("stage", "prod"), service.storedTags(arn));
        assertEquals(Map.of("team", "data"), held);
        assertEquals(Map.of(), service.storedTags(arn.replace("worker", "other")));
    }
}
