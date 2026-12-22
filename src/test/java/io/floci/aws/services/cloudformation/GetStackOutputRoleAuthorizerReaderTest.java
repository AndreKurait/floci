package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The reader of a read CloudFormation makes for a stack is the identity of the operation being run, else the caller of
 * the request being served, and nobody where there is neither: never the account's root.
 */
class GetStackOutputRoleAuthorizerReaderTest {

    private static final String ACCOUNT = "123456789012";
    private static final String KEY = "AKIAEXAMPLE";
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";
    private static final CallerArns CALLER = CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":user/stack-user",
            ACCOUNT);

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final IamService iamService = mock(IamService.class);
    private final RequestContext requestContext = mock(RequestContext.class);
    private final GetStackOutputRoleAuthorizer authorizer;

    @SuppressWarnings("unchecked")
    GetStackOutputRoleAuthorizerReaderTest() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        authorizer = new GetStackOutputRoleAuthorizer(iamService, mock(AssumeRolePolicyEvaluator.class),
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), config, mock(ServiceRoleAuthorizer.class),
                requestContext, scps);
    }

    private static ExecutionIdentity identity(boolean verified) {
        return new ExecutionIdentity(CALLER, CallerContext.of(List.of(ALLOW)), verified);
    }

    @Test
    void whereNoRequestIsServedAndNoOperationIsRunNobodyIsKnown() {
        when(requestContext.getAccessKeyId()).thenThrow(new ContextNotActiveException());

        assertTrue(authorizer.reader(ACCOUNT, "aws").isEmpty());
    }

    @Test
    void aRequestCarryingNoAccessKeyIsNobodyAndIsNotTheAccountsRoot() {
        when(requestContext.getAccessKeyId()).thenReturn(null);

        assertTrue(authorizer.reader(ACCOUNT, "aws").isEmpty());
        verify(iamService, never()).resolveCallerContext(anyString());
    }

    @Test
    void theIdentityOfTheOperationBeingRunIsTheReaderWhetherOrNotItsSignatureWasVerified() {
        for (boolean verified : new boolean[] {true, false}) {
            CloudFormationExecutionScope.run(identity(verified), () -> {
                Optional<Caller.Session> reader = authorizer.reader(ACCOUNT, "aws");

                assertEquals(CALLER, reader.orElseThrow().session());
                assertEquals(List.of(ALLOW), reader.orElseThrow().policies().identityPolicies());
            });
        }
    }

    @Test
    void theOperationsIdentityIsPreferredToTheRequestsCaller() {
        when(requestContext.getAccessKeyId()).thenReturn(KEY);

        CloudFormationExecutionScope.run(identity(false), () ->
                assertEquals(CALLER, authorizer.reader(ACCOUNT, "aws").orElseThrow().session()));

        verify(iamService, never()).resolveCallerContext(KEY);
    }

    @Test
    void theCallerOfARequestCarryingAnAccessKeyIsTheReaderWithItsOwnPolicies() {
        when(requestContext.getAccessKeyId()).thenReturn(KEY);
        when(iamService.resolveCallerArns(KEY)).thenReturn(Optional.of(CALLER));
        when(iamService.resolveCallerContext(KEY)).thenReturn(CallerContext.of(List.of("{\"Statement\":[]}")));

        Caller.Session reader = authorizer.reader(ACCOUNT, "aws").orElseThrow();

        assertEquals(CALLER, reader.session());
        assertEquals(List.of("{\"Statement\":[]}"), reader.policies().identityPolicies());
    }

    @Test
    void anAccessKeyIAMDoesNotKnowIsAReaderThatMayDoNothing() {
        when(requestContext.getAccessKeyId()).thenReturn(KEY);
        when(iamService.resolveCallerArns(KEY)).thenReturn(Optional.empty());

        Caller.Session reader = authorizer.reader(ACCOUNT, "aws").orElseThrow();

        assertTrue(reader.policies().identityPolicies().isEmpty());
    }

    @Test
    void anOperationStartedWithNoAccessKeyIsCapturedAsNobodyAndReadsNothing() {
        when(requestContext.getAccessKeyId()).thenReturn(null);
        ExecutionIdentity captured = authorizer.captureCaller(ACCOUNT, "aws");

        assertEquals(GetStackOutputRoleAuthorizer.Basis.NO_KEY, captured.basis());
        CloudFormationExecutionScope.run(captured, () -> assertTrue(authorizer.reader(ACCOUNT, "aws").isEmpty()));
    }

    @Test
    void anOperationStartedOnAThreadServingNoRequestReadsNothingWhateverThreadRunsIt() {
        when(requestContext.getAccessKeyId()).thenThrow(new ContextNotActiveException());
        ExecutionIdentity captured = authorizer.captureCaller(ACCOUNT, "aws");

        assertEquals(GetStackOutputRoleAuthorizer.Basis.NO_KEY, captured.basis());
        CloudFormationExecutionScope.run(captured, () -> assertTrue(authorizer.reader(ACCOUNT, "aws").isEmpty()));
    }

    @Test
    void anOperationWithNoAccessKeyThatRunsUnderAnExecutionRoleReadsAsTheRole() {
        when(requestContext.getAccessKeyId()).thenReturn(null);
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/stack-role";
        ExecutionIdentity role = authorizer.executionIdentity(
                roleArn, ACCOUNT, "stack-id", "aws", authorizer.captureCaller(ACCOUNT, "aws"));

        assertEquals(GetStackOutputRoleAuthorizer.Basis.RESOLVED, role.basis());
        CloudFormationExecutionScope.run(role, () -> {
            Caller.Session reader = authorizer.reader(ACCOUNT, "aws").orElseThrow();

            assertEquals(role.caller(), reader.session());
            assertTrue(reader.policies().identityPolicies().isEmpty());
        });
    }

    @Test
    void theDefaultTestKeyReadsAsTheAccountsRootAsRequestEnforcementLetsItThrough() {
        when(requestContext.getAccessKeyId()).thenReturn("test");
        ExecutionIdentity captured = authorizer.captureCaller(ACCOUNT, "aws");

        assertEquals(GetStackOutputRoleAuthorizer.Basis.LEGACY_KEY, captured.basis());
        CloudFormationExecutionScope.run(captured, () -> {
            Caller.Session reader = authorizer.reader(ACCOUNT, "aws").orElseThrow();

            assertEquals(CallerContext.accountRoot().identityPolicies(), reader.policies().identityPolicies());
            assertEquals(captured.caller(), reader.session());
        });
        assertEquals(CallerContext.accountRoot().identityPolicies(),
                authorizer.reader(ACCOUNT, "aws").orElseThrow().policies().identityPolicies());
    }

    @Test
    void anotherUnmappedKeyIsNotTakenForTheTestKey() {
        when(requestContext.getAccessKeyId()).thenReturn(KEY);
        ExecutionIdentity captured = authorizer.captureCaller(ACCOUNT, "aws");

        assertEquals(GetStackOutputRoleAuthorizer.Basis.RESOLVED, captured.basis());
        CloudFormationExecutionScope.run(captured, () ->
                assertTrue(authorizer.reader(ACCOUNT, "aws").orElseThrow().policies().identityPolicies().isEmpty()));
    }
}
