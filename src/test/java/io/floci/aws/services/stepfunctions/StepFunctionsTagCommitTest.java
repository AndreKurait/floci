package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * Tags are an authorization input: a refused store write must leave every reader the tags the store holds, for a state
 * machine and an activity, read through the service and through what IAM reads ({@link StepFunctionsService#storedTags}).
 */
class StepFunctionsTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String DEFINITION = "{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");

    enum Kind { STATE_MACHINE, ACTIVITY }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private Refusing<StateMachine> machines;
    private Refusing<Activity> activities;
    private StepFunctionsService service;
    private String machineArn;
    private String activityArn;

    private final class Refusing<V> extends InMemoryStorage<String, V> {
        @Override
        public synchronized void put(String key, V value) {
            refuseWhenAsked();
            super.put(key, value);
        }

        @Override
        public synchronized void putAllAtomically(Map<String, V> entries) {
            refuseWhenAsked();
            super.putAllAtomically(entries);
        }

        private void refuseWhenAsked() {
            if (refuse.get()) {
                throw new IllegalStateException("the store refused the write");
            }
        }
    }

    @BeforeEach
    void setUp() {
        machines = new Refusing<>();
        activities = new Refusing<>();
        InMemoryStorageFactory factory = new InMemoryStorageFactory(ACCOUNT)
                .withStore("sfn-state-machines.json", machines)
                .withStore("sfn-activities.json", activities);
        service = new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), mock(AslExecutor.class),
                JacksonConfig.jsonMapper(), mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class),
                mock(KmsService.class), mock(StepFunctionsKeyAuthorizer.class));
        machineArn = service.createStateMachine("tagged", DEFINITION, "arn:aws:iam::" + ACCOUNT + ":role/sfn",
                "STANDARD", REGION, SEED).getStateMachineArn();
        activityArn = service.createActivity("tagged", REGION, SEED).getActivityArn();
    }

    private String arn(Kind kind) {
        return kind == Kind.STATE_MACHINE ? machineArn : activityArn;
    }

    private Map<String, String> listed(Kind kind) {
        return kind == Kind.STATE_MACHINE ? machines.scan(key -> true).getFirst().getTags()
                : activities.scan(key -> true).getFirst().getTags();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn(kind), Map.of("env", "dev", "extra", "x")));

        assertEquals(SEED, listed(kind));
        assertEquals(SEED, service.storedTags(arn(kind)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.untagResource(arn(kind), List.of("env", "team")));

        assertEquals(SEED, listed(kind));
        assertEquals(SEED, service.storedTags(arn(kind)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn(kind), Map.of("env", "dev")));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn(kind), List.of("team")));
        refuse.set(false);

        service.tagResource(arn(kind), Map.of("owner", "ops"));

        Map<String, String> expected = Map.of("env", "prod", "team", "blue", "owner", "ops");
        assertEquals(expected, listed(kind));
        assertEquals(expected, service.storedTags(arn(kind)));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook(Kind kind) {
        Map<String, String> before = listed(kind);

        service.tagResource(arn(kind), Map.of("env", "dev"));
        Map<String, String> middle = listed(kind);
        service.untagResource(arn(kind), List.of("team"));

        assertEquals(SEED, before);
        assertEquals(Map.of("env", "dev", "team", "blue"), middle);
        assertEquals(Map.of("env", "dev"), service.storedTags(arn(kind)));
        assertNotSame(before, middle);
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }
}
