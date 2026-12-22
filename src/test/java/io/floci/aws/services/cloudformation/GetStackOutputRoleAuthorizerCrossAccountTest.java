package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A caller reads a stack's outputs through DescribeStacks only in its own account: a stack has no resource-based
 * policy, so an identity policy that allows the action on another account's stack ARN still does not reach it.
 */
class GetStackOutputRoleAuthorizerCrossAccountTest {

    private static final String CALLER_ACCOUNT = "123456789012";
    private static final String OTHER_ACCOUNT = "210987654321";
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final GetStackOutputRoleAuthorizer authorizer;

    @SuppressWarnings("unchecked")
    GetStackOutputRoleAuthorizerCrossAccountTest() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        authorizer = new GetStackOutputRoleAuthorizer(mock(IamService.class), mock(AssumeRolePolicyEvaluator.class),
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), config, mock(ServiceRoleAuthorizer.class),
                mock(RequestContext.class), scps);
    }

    @Test
    void aStackOfAnotherAccountIsRefusedWhateverTheCallersIdentityPolicyAllows() {
        ExecutionIdentity caller = new ExecutionIdentity(
                CallerArns.accountRoot("arn:aws:iam::" + CALLER_ACCOUNT + ":root", CALLER_ACCOUNT),
                CallerContext.of(List.of(ALLOW)), true);

        AwsException refused = assertThrows(AwsException.class, () -> authorizer.requireDescribeStacks(caller,
                "arn:aws:cloudformation:us-east-1:" + OTHER_ACCOUNT + ":stack/other/id"));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertTrue(refused.getMessage().contains("is not authorized to perform: cloudformation:DescribeStacks"),
                refused.getMessage());
        assertTrue(refused.getMessage().contains("because no resource-based policy allows the "
                + "cloudformation:DescribeStacks action"), refused.getMessage());
    }

    @Test
    void aStackOfTheCallersOwnAccountIsReadUnderItsIdentityPolicy() {
        ExecutionIdentity caller = new ExecutionIdentity(
                CallerArns.accountRoot("arn:aws:iam::" + CALLER_ACCOUNT + ":root", CALLER_ACCOUNT),
                CallerContext.of(List.of(ALLOW)), true);

        assertDoesNotThrow(() -> authorizer.requireDescribeStacks(caller,
                "arn:aws:cloudformation:us-east-1:" + CALLER_ACCOUNT + ":stack/own/id"));
    }
}
