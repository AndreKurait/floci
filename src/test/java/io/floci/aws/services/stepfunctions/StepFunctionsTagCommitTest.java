package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.assertWritesReplaceTheMap;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.Mockito.mock;

/**
 * Tags are an authorization input: a refused store write must leave every reader the tags the store holds, for a state
 * machine and an activity, read through the service and through what IAM reads ({@link StepFunctionsService#storedTags}).
 */
class StepFunctionsTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String DEFINITION = "{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Pass\",\"End\":true}}}";

    enum Kind { STATE_MACHINE, ACTIVITY }

    private final RefusingStore<StateMachine> machines = new RefusingStore<>();
    private final RefusingStore<Activity> activities = new RefusingStore<>();
    private StepFunctionsService service;
    private String machineArn;
    private String activityArn;

    @BeforeEach
    void setUp() {
        InMemoryStorageFactory factory = new InMemoryStorageFactory(ACCOUNT)
                .withStore("sfn-state-machines.json", machines)
                .withStore("sfn-activities.json", activities);
        service = new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), mock(AslExecutor.class),
                JacksonConfig.jsonMapper(), mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class),
                mock(KmsService.class), mock(StepFunctionsKeyAuthorizer.class));
        machineArn = service.createStateMachine("tagged", DEFINITION, "arn:aws:iam::" + ACCOUNT + ":role/sfn",
                "STANDARD", REGION, tags()).getStateMachineArn();
        activityArn = service.createActivity("tagged", REGION, tags()).getActivityArn();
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
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds(Kind kind) {
        RefusingStore<?> store = kind == Kind.STATE_MACHINE ? machines : activities;
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagResource(arn(kind), tags),
                keys -> service.untagResource(arn(kind), keys), () -> service.storedTags(arn(kind)), () -> listed(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteReplacesTheMapWhole(Kind kind) {
        assertWritesReplaceTheMap(() -> listed(kind), tags -> service.tagResource(arn(kind), tags),
                keys -> service.untagResource(arn(kind), keys));
    }
}
