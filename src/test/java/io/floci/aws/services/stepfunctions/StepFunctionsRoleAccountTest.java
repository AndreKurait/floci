package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.MapRun;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement a state machine's role has to be one of its own account, as a role can be passed only to a
 * service of its own account: CreateStateMachine and UpdateStateMachine refuse another account's.
 */
class StepFunctionsRoleAccountTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEFINITION = "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"End\":true}}}";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/sfn";
    private static final String OTHER_ACCOUNTS_ROLE = "arn:aws:iam::444455556666:role/sfn";
    private static final String REFUSED = "The role " + OTHER_ACCOUNTS_ROLE
            + " belongs to another account than the state machine's.";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private StepFunctionsService service;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(AccountAwareStorageBackend.<StateMachine>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<Execution>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<Activity>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<MapRun>inMemory(ACCOUNT))
                .doReturn(AccountAwareStorageBackend.<StateMachineAlias>inMemory(ACCOUNT))
                .when(factory).create(anyString(), anyString(), any());
        service = new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), null, JacksonConfig.jsonMapper(),
                mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class), mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class), Clock.systemUTC(), config, null);
    }

    @Test
    void anotherAccountsRoleIsRefusedForAStateMachineUnderEnforcementOnly() {
        String created = service.createStateMachine("before", DEFINITION, OTHER_ACCOUNTS_ROLE, "STANDARD", REGION,
                Map.of()).getStateMachineArn();
        assertEquals(OTHER_ACCOUNTS_ROLE, service.describeStateMachine(created).getRoleArn());

        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        AwsException refused = assertThrows(AwsException.class, () -> service.createStateMachine("refused",
                DEFINITION, OTHER_ACCOUNTS_ROLE, "STANDARD", REGION, Map.of()));
        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(REFUSED, refused.getMessage());

        String own = service.createStateMachine("own", DEFINITION, ROLE, "STANDARD", REGION, Map.of())
                .getStateMachineArn();
        AwsException refusedUpdate = assertThrows(AwsException.class, () -> service.updateStateMachine(own,
                new StepFunctionsService.UpdateStateMachineRequest(null, OTHER_ACCOUNTS_ROLE, null, false, null, false,
                        null, false, false, null)));
        assertEquals(REFUSED, refusedUpdate.getMessage());
        assertEquals(ROLE, service.describeStateMachine(own).getRoleArn());
    }
}
