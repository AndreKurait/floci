package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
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
    private static final String TARGET = "210987654321";
    private static final String EXECUTION_ROLE_NAME = "AWSCloudFormationStackSetExecutionRole";
    private static final String EXECUTION_ROLE = "arn:aws:iam::" + TARGET + ":role/" + EXECUTION_ROLE_NAME;
    private static final String ROLE_POLICY = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"ssm:GetParameters\","
            + "\"Resource\":\"*\"}}";
    private static final CallerArns CALLER = CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":user/stack-user",
            ACCOUNT);

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final IamService iamService = mock(IamService.class);
    private final RequestContext requestContext = mock(RequestContext.class);
    private final AssumeRolePolicyEvaluator trust = mock(AssumeRolePolicyEvaluator.class);
    private final GetStackOutputRoleAuthorizer authorizer;

    @SuppressWarnings("unchecked")
    GetStackOutputRoleAuthorizerReaderTest() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        authorizer = new GetStackOutputRoleAuthorizer(iamService, trust,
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

        assertEquals(GetStackOutputRoleAuthorizer.Basis.EXECUTION_ROLE, role.basis());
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

    private void executionRoleInTheTargetAccount(TrustDecision trustOfTheAdministrator) {
        IamRole role = new IamRole("AROAEXEC", EXECUTION_ROLE_NAME, "/", EXECUTION_ROLE, "{\"Statement\":[]}");
        when(iamService.findRole(TARGET, EXECUTION_ROLE_NAME)).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(EXECUTION_ROLE)).thenReturn(CallerContext.of(List.of(ROLE_POLICY)));
        when(trust.decideAssumeRole(any(IamRole.class), any(), anyString(), anyMap())).thenReturn(trustOfTheAdministrator);
    }

    @Test
    void aStackSetInstanceReadsAsTheTargetAccountsExecutionRoleNotAsTheAdministrator() {
        executionRoleInTheTargetAccount(TrustDecision.ALLOW_ACCOUNT);

        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", identity(true), false);

        assertEquals(GetStackOutputRoleAuthorizer.Basis.EXECUTION_ROLE, instance.basis());
        assertTrue(instance.signatureVerified());
        assertEquals(EXECUTION_ROLE, instance.caller().principalArn());
        CloudFormationExecutionScope.run(instance, () -> {
            Caller.Session reader = authorizer.reader(TARGET, "aws").orElseThrow();

            assertEquals(instance.caller(), reader.session());
            assertEquals(List.of(ROLE_POLICY), reader.policies().identityPolicies());
        });
    }

    @Test
    void aStackSetInstanceWhoseAdministratorIsNotVerifiedReadsAsTheRoleWithoutProviderAuthority() {
        executionRoleInTheTargetAccount(TrustDecision.ALLOW);

        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", identity(false), false);

        assertEquals(EXECUTION_ROLE, instance.caller().principalArn());
        assertFalse(instance.signatureVerified());
        CloudFormationExecutionScope.run(instance, () -> assertTrue(CloudFormationExecutionScope.current().isEmpty()));
    }

    @Test
    void aStackSetInstanceWhoseExecutionRoleIsNotInTheTargetAccountReadsNothing() {
        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", identity(true), false);

        assertEquals(GetStackOutputRoleAuthorizer.Basis.NO_EXECUTION_ROLE, instance.basis());
        assertFalse(instance.signatureVerified());
        CloudFormationExecutionScope.run(instance, () -> {
            AwsException refused = assertThrows(AwsException.class, () -> authorizer.reader(TARGET, "aws"));

            assertEquals("AccessDeniedException", refused.getErrorCode());
            assertTrue(refused.getMessage().contains(EXECUTION_ROLE));
        });
    }

    @Test
    void aStackSetInstanceWhoseExecutionRoleDoesNotTrustTheAdministratorReadsNothing() {
        for (TrustDecision decision : new TrustDecision[] {TrustDecision.NEUTRAL, TrustDecision.EXPLICIT_DENY}) {
            executionRoleInTheTargetAccount(decision);

            ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                    TARGET, "aws", "us-east-1", identity(true), false);

            assertEquals(GetStackOutputRoleAuthorizer.Basis.NO_EXECUTION_ROLE, instance.basis());
            CloudFormationExecutionScope.run(instance, () ->
                    assertThrows(AwsException.class, () -> authorizer.reader(TARGET, "aws")));
        }
    }

    @Test
    void anAdministratorThatNamesNoCredentialStaysUnnamedForTheStackSetInstance() {
        when(requestContext.getAccessKeyId()).thenReturn(null);
        ExecutionIdentity automatic = authorizer.captureCaller(ACCOUNT, "aws");
        executionRoleInTheTargetAccount(TrustDecision.ALLOW_ACCOUNT);

        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(TARGET, "aws", "us-east-1", automatic, false);

        assertSame(automatic, instance);
        CloudFormationExecutionScope.run(instance, () -> assertTrue(authorizer.reader(TARGET, "aws").isEmpty()));
    }

    /** The role StackSets makes in a target account has administrator permissions, whoever set the deployment off. */
    @Test
    void anInstanceWithServiceManagedPermissionsIsAnAdministratorWithinTheAccountsServiceControlPolicies() {
        when(requestContext.getAccessKeyId()).thenReturn(null);
        List<List<String>> ceiling = List.of(List.of(ROLE_POLICY));
        when(iamService.effectiveScpLevels(TARGET)).thenReturn(ceiling);

        for (ExecutionIdentity administrator : List.of(identity(true), authorizer.captureCaller(ACCOUNT, "aws"))) {
            ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                    TARGET, "aws", "us-east-1", administrator, true);

            assertEquals(GetStackOutputRoleAuthorizer.Basis.EXECUTION_ROLE, instance.basis());
            assertEquals(administrator.signatureVerified(), instance.signatureVerified());
            assertTrue(instance.caller().principalArn().matches(
                    "arn:aws:iam::" + TARGET + ":role/stacksets-exec-[0-9a-f]{32}"), instance.caller().principalArn());
            assertEquals(ceiling, instance.policies().scpLevels());
            CloudFormationExecutionScope.run(instance, () -> {
                assertEquals(instance.caller(), authorizer.reader(TARGET, "aws").orElseThrow().session());
                assertFalse(authorizer.forwardsCaller());
            });
        }
        verify(iamService, never()).findRole(TARGET, EXECUTION_ROLE_NAME);
    }

    /** What a state machine's task asks for as its role is decided for that role, and forwarded for it. */
    @Test
    void aServiceCallIsMadeAsTheRoleItNames() {
        executionRoleInTheTargetAccount(TrustDecision.ALLOW);

        ExecutionIdentity caller = authorizer.serviceCaller(EXECUTION_ROLE, "aws");

        assertEquals(EXECUTION_ROLE, caller.caller().principalArn());
        CloudFormationExecutionScope.run(caller, () -> {
            assertEquals(List.of(ROLE_POLICY),
                    authorizer.reader(TARGET, "aws").orElseThrow().policies().identityPolicies());
            assertTrue(authorizer.forwardsCaller());
        });

        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertNull(authorizer.serviceCaller(EXECUTION_ROLE, "aws"));
    }

    @Test
    void withoutEnforcementTheStackSetInstanceKeepsTheAdministratorsIdentity() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        ExecutionIdentity administrator = identity(true);

        assertSame(administrator, authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", administrator, false));
        verify(iamService, never()).findRole(anyString(), anyString());
    }
}
