package io.floci.aws.services.iot;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iot.model.IotTopicRule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** A rule's Lambda action is the call of AWS IoT itself, which the function's policy decides for the rule's ARN. */
class IotRuleActionAccessTest {

    private static final String RULE = "arn:aws:iot:us-east-1:111122223333:rule/readings";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:111122223333:function:store";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final ServiceCallAuthorizer calls = mock(ServiceCallAuthorizer.class);
    private final IotRuleActionAccess access = new IotRuleActionAccess(config, roles, roleAccess, calls);
    private final IotTopicRule rule = new IotTopicRule();

    @BeforeEach
    void setUp() {
        rule.setRuleArn(RULE);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(calls.authorize(any(), any(), any(), any(), any())).thenReturn(Decision.DENY);
    }

    @Test
    void aFunctionIsInvokedForTheRuleItsPolicyAllows() {
        when(calls.authorize("iot", "lambda:InvokeFunction", FUNCTION, RULE, "111122223333"))
                .thenReturn(Decision.ALLOW);

        assertDoesNotThrow(() -> access.requireFunction(rule, FUNCTION, "us-east-1"));
        assertDoesNotThrow(() -> access.requireFunction(rule, "store", "us-east-1"));

        AwsException refused = assertThrows(AwsException.class,
                () -> access.requireFunction(rule, FUNCTION + ":live", "us-east-1"));
        assertEquals("AccessDeniedException", refused.getErrorCode());
    }

    @Test
    void nothingIsDecidedWithoutEnforcement() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertDoesNotThrow(() -> access.requireFunction(rule, FUNCTION, "us-east-1"));
        assertDoesNotThrow(() -> access.requireRole(rule, null, "sns:Publish", null, "us-east-1"));
        verifyNoInteractions(roles, roleAccess, calls);
    }
}
