package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.SfnMockLoader;
import io.floci.aws.services.stepfunctions.StepFunctionsEventPublisher;
import io.floci.aws.services.stepfunctions.StepFunctionsKeyAuthorizer;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** {@code AWS::StepFunctions::StateMachine} against a real in-memory Step Functions service. */
class StepFunctionsCfnProvisionerTest {

    private static final String TYPE = "AWS::StepFunctions::StateMachine";
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String PASS = "{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final String SUCCEED = "{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Succeed\"}}}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final StepFunctionsService service = service();
    private final CfnResourceDispatcher dispatcher = CfnProvisionerFixture.builder().objectMapper(mapper)
            .stepFunctions(service).build();

    /**
     * The rollback of an update that replaced the state machine was skipped, and only the record of that one tells which
     * it displaced. The next one keeps that record, which must not pass for a sign that it wrote nothing.
     */
    @Test
    void anUpdateThatFailsAfterItWroteOwesItsUndoBesideTheRecordOfAReplacement() {
        StackResource first = provision(null, null, "one", PASS, "");
        StackResource replaced = provision(first, properties("one", PASS, ""), "two", PASS, "");
        assertEquals("CREATE_COMPLETE", replaced.getStatus(), replaced.getStatusReason());

        doThrow(new AwsException("TooManyTags", "No more tags", 400)).when(service).tagResource(anyString(), any());

        StackResource failed = provision(replaced, properties("two", PASS, ""), "two", SUCCEED, "team");

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals(SUCCEED, service.describeStateMachine(replaced.getPhysicalId()).getDefinition());
        assertTrue(dispatcher.requiresUpdateRecovery(failed), "the update is still to be undone");
    }

    private StackResource provision(StackResource before, String previous, String name, String definition,
                                    String tagKey) {
        return dispatcher.provision("Machine", TYPE, mapper.readTree(properties(name, definition, tagKey)), engine(),
                REGION, ACCOUNT, "stack", before == null ? null : before.getPhysicalId(),
                before == null ? Map.of() : before.getAttributes(), event -> { },
                previous == null ? null : mapper.readTree(previous), null, null, engine());
    }

    private String properties(String name, String definition, String tagKey) {
        String tags = tagKey.isEmpty() ? "" : ", \"Tags\": [{\"Key\": \"" + tagKey + "\", \"Value\": \"b\"}]";
        return "{\"StateMachineName\": \"" + name + "\", \"RoleArn\": \"arn:aws:iam::" + ACCOUNT + ":role/sfn\", "
                + "\"DefinitionString\": " + mapper.writeValueAsString(definition) + tags + "}";
    }

    private CloudFormationTemplateEngine engine() {
        return CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper, value -> value);
    }

    private StepFunctionsService service() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        return spy(new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), null, mapper,
                mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class), mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class), Clock.systemUTC()));
    }
}
