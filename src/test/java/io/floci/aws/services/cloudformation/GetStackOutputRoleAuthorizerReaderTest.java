package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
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
import io.floci.aws.testing.AwsRefusals;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
    private static final String ADMINISTRATION_ROLE_NAME = "AWSCloudFormationStackSetAdministrationRole";
    private static final String ROLE_POLICY = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"ssm:GetParameters\","
            + "\"Resource\":\"*\"}}";
    private static final CallerArns CALLER = CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":user/stack-user",
            ACCOUNT);

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final IamService iamService = mock(IamService.class);
    private final RequestContext requestContext = mock(RequestContext.class);
    private final AssumeRolePolicyEvaluator trust = mock(AssumeRolePolicyEvaluator.class);
    private final ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
    private final GetStackOutputRoleAuthorizer authorizer;

    @SuppressWarnings("unchecked")
    GetStackOutputRoleAuthorizerReaderTest() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        authorizer = new GetStackOutputRoleAuthorizer(iamService, trust,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), config, serviceRoles, requestContext,
                scps);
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
    void aCallerWhoseSessionHasEndedRunsNoOperationAsTheAccountsRoot() {
        when(requestContext.getAccessKeyId()).thenReturn("ASIAENDED");
        doThrow(new AwsException("ExpiredTokenException", IamEnforcementFilter.EXPIRED_TOKEN, 403)).when(iamService)
                .refuseEndedSession("ASIAENDED");

        AwsRefusals.assertRefused("ExpiredTokenException", 403, IamEnforcementFilter.EXPIRED_TOKEN,
                () -> authorizer.captureCaller(ACCOUNT, "aws"));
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
        role(TARGET, EXECUTION_ROLE_NAME, ROLE_POLICY);
        role(ACCOUNT, ADMINISTRATION_ROLE_NAME, ALLOW);
        when(trust.decideAssumeRole(any(IamRole.class), any(), anyString(), anyMap())).thenReturn(trustOfTheAdministrator);
    }

    private void role(String account, String name, String policy) {
        String arn = "arn:aws:iam::" + account + ":role/" + name;
        when(iamService.findRole(account, name)).thenReturn(
                Optional.of(new IamRole("AROA" + name, name, "/", arn, "{\"Statement\":[]}")));
        when(iamService.resolvePrincipalContext(arn)).thenReturn(CallerContext.of(List.of(policy)));
    }

    private static StackSetRoles roles(String administrationRoleArn, String executionRoleName) {
        return new StackSetRoles("arn:aws:cloudformation:us-east-1:" + ACCOUNT + ":stackset/set:id", false,
                administrationRoleArn, executionRoleName, null);
    }

    private static String untrusted(String executionRole, String administrationRole) {
        return "Account " + TARGET + " should have '" + executionRole + "' role with trust relationship to Role '"
                + administrationRole + "'.";
    }

    @Test
    void aStackSetInstanceReadsAsTheTargetAccountsExecutionRoleNotAsTheAdministrator() {
        executionRoleInTheTargetAccount(TrustDecision.ALLOW_ACCOUNT);

        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", identity(true), StackSetRoles.DEFAULTS);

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
                TARGET, "aws", "us-east-1", identity(false), StackSetRoles.DEFAULTS);

        assertEquals(EXECUTION_ROLE, instance.caller().principalArn());
        assertFalse(instance.signatureVerified());
        CloudFormationExecutionScope.run(instance, () -> assertTrue(CloudFormationExecutionScope.current().isEmpty()));
    }

    @Test
    void aStackSetInstanceWhoseExecutionRoleIsNotInTheTargetAccountReadsNothing() {
        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", identity(true), StackSetRoles.DEFAULTS);

        assertEquals(GetStackOutputRoleAuthorizer.Basis.NO_EXECUTION_ROLE, instance.basis());
        assertFalse(instance.signatureVerified());
        CloudFormationExecutionScope.run(instance, () -> {
            AwsException refused = assertThrows(AwsException.class, () -> authorizer.reader(TARGET, "aws"));

            assertEquals("AccessDeniedException", refused.getErrorCode());
            assertTrue(refused.getMessage().contains(EXECUTION_ROLE));
        });
    }

    @Test
    void theRoleAStackSetNamesIsTheOneItsInstanceActsAs() {
        executionRoleInTheTargetAccount(TrustDecision.ALLOW_ACCOUNT);
        role(TARGET, "named", ALLOW);

        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", identity(true), roles(null, "named"));

        assertEquals("arn:aws:iam::" + TARGET + ":role/named", instance.caller().principalArn());
        assertEquals(List.of(ALLOW), instance.policies().identityPolicies());
        assertEquals(Optional.of(untrusted("absent", ADMINISTRATION_ROLE_NAME)), authorizer.stackSetRoleRefusal(
                TARGET, "aws", "us-east-1", identity(true), roles(null, "absent")));
    }

    @Test
    void anInstanceIsRefusedWhereTheAdministrationRoleIsNotCloudFormationsOrMayNotAssumeItsRole() {
        executionRoleInTheTargetAccount(TrustDecision.ALLOW_ACCOUNT);
        assertEquals(Optional.empty(), authorizer.stackSetRoleRefusal(TARGET, "aws", "us-east-1", identity(true),
                roles(null, null)));

        role(ACCOUNT, ADMINISTRATION_ROLE_NAME, ROLE_POLICY);
        assertEquals(Optional.of(untrusted(EXECUTION_ROLE_NAME, ADMINISTRATION_ROLE_NAME)),
                authorizer.stackSetRoleRefusal(TARGET, "aws", "us-east-1", identity(true), roles(null, null)));

        String named = "arn:aws:iam::" + ACCOUNT + ":role/path/named";
        StackSetRoles roles = roles(named, null);
        when(serviceRoles.refusal(eq(named), eq(ACCOUNT), anyString(), eq(roles.stackSetArn()), anyList()))
                .thenReturn(Optional.of("The role does not exist."));
        assertEquals(Optional.of("Account " + ACCOUNT + " should have 'named' role with trust relationship to"
                + " CloudFormation service."),
                authorizer.stackSetRoleRefusal(TARGET, "aws", "us-east-1", identity(true), roles));
        assertEquals(GetStackOutputRoleAuthorizer.Basis.NO_EXECUTION_ROLE, authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", identity(true), roles).basis());
    }

    @Test
    void aStackSetInstanceWhoseExecutionRoleDoesNotTrustTheAdministratorReadsNothing() {
        for (TrustDecision decision : new TrustDecision[] {TrustDecision.NEUTRAL, TrustDecision.EXPLICIT_DENY}) {
            executionRoleInTheTargetAccount(decision);

            ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                    TARGET, "aws", "us-east-1", identity(true), StackSetRoles.DEFAULTS);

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

        ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                TARGET, "aws", "us-east-1", automatic, StackSetRoles.DEFAULTS);

        assertSame(automatic, instance);
        CloudFormationExecutionScope.run(instance, () -> assertTrue(authorizer.reader(TARGET, "aws").isEmpty()));
    }

    /** A role the instance makes carries the cap of the delegation that deploys it, else of who made the set. */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {"first, second, first", "none, second, second", "none, none, none"})
    void aStackSetInstanceCarriesTheBoundaryOfItsAdministratorElseOfItsStackSet(String administrator, String stackSet,
                                                                                String expected) {
        executionRoleInTheTargetAccount(TrustDecision.ALLOW_ACCOUNT);
        ExecutionIdentity caller = identity(true).withRoleBoundary(administrator);

        for (boolean serviceManaged : List.of(true, false)) {
            assertEquals(expected, authorizer.stackSetInstanceIdentity(TARGET, "aws", "us-east-1", caller,
                    new StackSetRoles(null, serviceManaged, null, null, stackSet)).roleBoundaryArn());
        }
    }

    /** The role StackSets makes in a target account has administrator permissions, whoever set the deployment off. */
    @Test
    void anInstanceWithServiceManagedPermissionsIsAnAdministratorWithinTheAccountsServiceControlPolicies() {
        when(requestContext.getAccessKeyId()).thenReturn(null);
        List<List<String>> ceiling = List.of(List.of(ROLE_POLICY));
        when(iamService.effectiveScpLevels(TARGET)).thenReturn(ceiling);

        for (ExecutionIdentity administrator : List.of(identity(true), authorizer.captureCaller(ACCOUNT, "aws"))) {
            ExecutionIdentity instance = authorizer.stackSetInstanceIdentity(
                    TARGET, "aws", "us-east-1", administrator, new StackSetRoles(null, true, null, "named", null));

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
                TARGET, "aws", "us-east-1", administrator, StackSetRoles.DEFAULTS));
        verify(iamService, never()).findRole(anyString(), anyString());
    }
}
