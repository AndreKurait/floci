package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NestedTaskCredentialsTest {
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:states:::http:invoke", "arn:aws:states:us-east-1:000000000111:activity:work",
            "arn:aws:sqs:us-east-1:000000000111:queue"})
    void aTaskThatIsNotALambdaOrServiceIntegrationFailsBeforeRoleLookup(String resource) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        IamService iam = mock(IamService.class);
        LambdaTaskAuthorizer authorizer = mock(LambdaTaskAuthorizer.class);
        NestedTaskCredentials credentials = new NestedTaskCredentials(iam, config, authorizer);
        assertThrows(AslExecutor.FailStateException.class,
                () -> credentials.account(JacksonConfig.jsonMapper().createObjectNode().put(
                        "RoleArn", "arn:aws:iam::000000000222:role/target"),
                        resource, JacksonConfig.jsonMapper().createObjectNode(), new StateMachine()));
        verifyNoInteractions(iam, authorizer);
    }

    /** The execution role assumes a task's Credentials role, nested execution or not, so it is refused there first. */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:states:::lambda:invoke", "arn:aws:states:::states:startExecution.sync:2",
            "arn:aws:states:::aws-sdk:sfn:startExecution"})
    void underEnforcementAnExecutionRoleTheAuthorizerRefusesAssumesNoCredentialsRole(String resource) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        IamService iam = mock(IamService.class);
        String target = "arn:aws:iam::000000000222:role/target";
        IamRole role = new IamRole();
        role.setArn(target);
        when(iam.findRole("000000000222", "target")).thenReturn(Optional.of(role));
        LambdaTaskAuthorizer authorizer = mock(LambdaTaskAuthorizer.class);
        doThrow(new AslExecutor.FailStateException("States.Permissions", "another account's role"))
                .when(authorizer).requireOwnAccountExecutionRole(any());
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn("arn:aws:states:us-east-1:000000000111:stateMachine:parent");
        machine.setRoleArn("arn:aws:iam::000000000333:role/exec");
        NestedTaskCredentials credentials = new NestedTaskCredentials(iam, config, authorizer);

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> credentials.account(JacksonConfig.jsonMapper().createObjectNode().put("RoleArn", target),
                        resource, JacksonConfig.jsonMapper().createObjectNode().put("StateMachineArn",
                                "arn:aws:states:us-east-1:000000000222:stateMachine:child"), machine));

        assertEquals("States.Permissions", refused.error);
        assertEquals("another account's role", refused.cause);
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:states:::lambda:invoke", "arn:aws:lambda:us-east-1:000000000111:function:f",
            "arn:aws:states:::sqs:sendMessage.waitForTaskToken", "arn:aws:states:::aws-sdk:sfn:sendTaskSuccess",
            "arn:aws:states:::states:startExecution.sync:2", "arn:aws-cn:states:::dynamodb:putItem"})
    void lambdaAndServiceTasksRunInTheirRolesAccount(String resource) {
        assertTrue(NestedTaskCredentials.routes(resource));
    }

    @Test
    void anActivityAndAnHttpTaskKeepTheMachinesAccount() {
        assertFalse(NestedTaskCredentials.routes("arn:aws:states:us-east-1:000000000111:activity:work"));
        assertFalse(NestedTaskCredentials.routes("arn:aws:states:::http:invoke"));
    }

    /** An API Gateway task reaches only an API of the state machine's account, whose lookup stays there. */
    @Test
    void anApiGatewayTaskKeepsTheMachinesAccount() {
        assertFalse(NestedTaskCredentials.routes("arn:aws:states:::apigateway:invoke"));
    }

    @Test
    void theMachineInAnotherAccountKeepsItsNameRegionAndRole() {
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn("arn:aws:states:eu-west-1:000000000111:stateMachine:m");
        machine.setRoleArn("arn:aws:iam::000000000111:role/execution");

        StateMachine view = NestedTaskCredentials.inAccount(machine, "000000000222");

        assertEquals("arn:aws:states:eu-west-1:000000000222:stateMachine:m", view.getStateMachineArn());
        assertEquals(machine.getRoleArn(), view.getRoleArn());
        assertSame(machine, NestedTaskCredentials.inAccount(machine, null));
        assertSame(machine, NestedTaskCredentials.inAccount(machine, "000000000111"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:states:::states:startExecution", "arn:aws:states:::states:startExecution.sync",
            "arn:aws:states:::states:startExecution.sync:2", "arn:aws:states:::states:startExecution.waitForTaskToken",
            "arn:aws:states:::aws-sdk:sfn:startExecution", "arn:aws:states:::aws-sdk:sfn:startSyncExecution",
            "arn:aws:states:::aws-sdk:sfn:startExecution.waitForTaskToken",
            "arn:aws:states:::aws-sdk:sfn:startSyncExecution.waitForTaskToken"})
    void aNestedExecutionOfAStateMachineInAnotherRegionFailsWithTheIntegrationsAccessError(String resource) {
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn("arn:aws:states:us-east-1:000000000111:stateMachine:parent");
        String sameRegion = "arn:aws:states:us-east-1:000000000111:stateMachine:child";
        String otherRegion = "arn:aws:states:eu-west-1:000000000111:stateMachine:child";

        NestedTaskCredentials.validateTarget(resource,
                JacksonConfig.jsonMapper().createObjectNode().put("StateMachineArn", sameRegion), machine, null);
        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> NestedTaskCredentials.validateTarget(resource,
                        JacksonConfig.jsonMapper().createObjectNode().put("StateMachineArn", otherRegion), machine, null));

        assertEquals(resource.contains("aws-sdk") ? "Sfn.SfnException" : "StepFunctions.AWSStepFunctionsException",
                refused.error);
        assertTrue(refused.cause.contains(otherRegion), refused.cause);
    }
}
