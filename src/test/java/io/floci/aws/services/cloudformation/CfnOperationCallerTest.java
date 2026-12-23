package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Who a service checks for what a stack has it do. */
class CfnOperationCallerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String ROLE = "arn:aws-cn:iam::123456789012:role/provisioner";
    private static final String MONITORING_ROLE = "arn:aws-cn:iam::123456789012:role/metrics";
    private static final String CREATE = "rds:CreateDBInstance";
    private static final Runnable NOTHING = () -> { };

    private final GetStackOutputRoleAuthorizer roleAuthorizer = mock(GetStackOutputRoleAuthorizer.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final CfnOperationCaller operationCaller = new CfnOperationCaller(roleAuthorizer, enforcement, regions,
            roleAccess());

    @BeforeEach
    void enforce() {
        when(enforcement.enforces()).thenReturn(true);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(regions.partitionForRegion("cn-north-1")).thenReturn("aws-cn");
    }

    @Test
    void itIsTheIdentityTheOperationActsAs() {
        Caller.Session role = new Caller.Session(CallerContext.of(List.of()),
                CallerArns.accountRoot("arn:aws-cn:iam::123456789012:root", ACCOUNT));
        when(roleAuthorizer.reader(ACCOUNT, "aws-cn")).thenReturn(Optional.of(role));

        assertEquals(role, operationCaller.caller("cn-north-1"));
    }

    @Test
    void anOperationThatNamesNobodyGivesACallerTheServiceRefusesAndNotNone() {
        when(roleAuthorizer.reader(ACCOUNT, "aws-cn")).thenReturn(Optional.empty());

        assertEquals(new Caller.Session(null, null), operationCaller.caller("cn-north-1"));
    }

    @Test
    void anOperationWhoseRoleIsNotToBeAssumedGivesACallerTheServiceRefusesToo() {
        when(roleAuthorizer.reader(ACCOUNT, "aws-cn"))
                .thenThrow(new AwsException("AccessDeniedException", "CloudFormation cannot assume the role.", 400));

        assertEquals(new Caller.Session(null, null), operationCaller.caller("cn-north-1"));
    }

    @Test
    void withEnforcementOffItIsNoneAndNobodyIsLookedUp() {
        when(enforcement.enforces()).thenReturn(false);

        assertNull(operationCaller.caller("cn-north-1"));
        assertSame(NOTHING, operationCaller.asRequested(ROLE, ACCOUNT, "cn-north-1").apply(NOTHING));
        assertDoesNotThrow(() -> passMonitoringRole(CREATE));
        verifyNoInteractions(roleAuthorizer);
    }

    /** A direct CreateDBInstance needs {@code iam:PassRole} on its monitoring role, for the service it goes to. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "iam:PassRole       | role/metrics | rds.amazonaws.com    | true",
            "iam:PassRole       | role/metrics | lambda.amazonaws.com | false",
            "iam:PassRole       | role/other   | rds.amazonaws.com    | false",
            "rds:*              | role/metrics | rds.amazonaws.com    | false"})
    void aRoleAStackHandsAServiceNeedsWhatTheDirectRequestNeeds(String action, String role, String service,
                                                               boolean passes) {
        reads("""
                {"Statement": {"Effect": "Allow", "Action": "%s", "Resource": "arn:aws-cn:iam::123456789012:%s",
                 "Condition": {"StringEquals": {"iam:PassedToService": "%s"}}}}""".formatted(action, role, service));

        if (passes) {
            assertDoesNotThrow(() -> passMonitoringRole(CREATE));
            return;
        }
        assertEquals("AccessDenied", assertThrows(AwsException.class, () -> passMonitoringRole(CREATE)).getErrorCode());
    }

    @Test
    void aRoleNobodyIsNamedForOrTheTableDoesNotReadIsRefused() {
        when(roleAuthorizer.reader(ACCOUNT, "aws-cn")).thenReturn(Optional.empty());
        assertEquals("AccessDenied", assertThrows(AwsException.class, () -> passMonitoringRole(CREATE)).getErrorCode());

        reads("{\"Statement\": {\"Effect\": \"Allow\", \"Action\": \"*\", \"Resource\": \"*\"}}");
        assertDoesNotThrow(() -> passMonitoringRole(CREATE));
        assertEquals("AccessDenied", assertThrows(AwsException.class,
                () -> passMonitoringRole("rds:CreateDBSubnetGroup")).getErrorCode());
    }

    /** CloudFormation makes the request for the caller of the operation, and an execution role makes it itself. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"ForAnyValue:StringEquals\": {\"aws:CalledVia\": \"cloudformation.amazonaws.com\"} | true  | false",
            "\"Bool\": {\"aws:ViaAWSService\": \"true\"}                                          | true  | false",
            "\"Bool\": {\"aws:ViaAWSService\": \"false\"}                                         | false | true"})
    void aRoleIsPassedThroughCloudFormationWithoutAnExecutionRoleAndDirectlyByOne(String condition, boolean callerPasses,
                                                                                  boolean rolePasses) {
        reads("""
                {"Statement": {"Effect": "Allow", "Action": "iam:PassRole", "Resource": "*", "Condition": {%s}}}"""
                .formatted(condition));
        when(roleAuthorizer.forwardsCaller()).thenCallRealMethod();
        CallerArns someone = new CallerArns(ROLE, ROLE);

        assertEquals(callerPasses, passesAs(new ExecutionIdentity(someone, CallerContext.of(List.of()), true)));
        assertEquals(rolePasses, passesAs(new ExecutionIdentity(someone, CallerContext.of(List.of()), true,
                GetStackOutputRoleAuthorizer.Basis.EXECUTION_ROLE)));
    }

    private boolean passesAs(ExecutionIdentity identity) {
        return CloudFormationExecutionScope.call(identity, () -> {
            try {
                passMonitoringRole(CREATE);
                return true;
            } catch (AwsException refused) {
                assertEquals("AccessDenied", refused.getErrorCode());
                return false;
            }
        });
    }

    private void passMonitoringRole(String operation) {
        operationCaller.requireMayPassRoles(operation, Map.of("MonitoringRoleArn", MONITORING_ROLE), "cn-north-1");
    }

    private void reads(String policy) {
        when(roleAuthorizer.reader(ACCOUNT, "aws-cn")).thenReturn(Optional.of(new Caller.Session(
                CallerContext.of(List.of(policy)), new CallerArns(ROLE, ROLE))));
    }

    /** The real check over the generated tables, with no resource policy and no stored role to read. */
    @SuppressWarnings("unchecked")
    private static RoleResourceAccessAuthorizer roleAccess() {
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> Collections.emptyIterator());
        IamService iam = mock(IamService.class);
        return new RoleResourceAccessAuthorizer(iam, new IamPolicyEvaluator(JacksonConfig.jsonMapper()), providers,
                new ResourceArnBuilder(), conditions, new PassedRoleLookups(iam, List.of()));
    }

    @Test
    void whatARequestSetsOffRunsAsTheRoleItNamesOnAnotherThread() throws Exception {
        CallerArns requester = CallerArns.accountRoot("arn:aws-cn:iam::123456789012:root", ACCOUNT);
        ExecutionIdentity caller = new ExecutionIdentity(requester, CallerContext.of(List.of()));
        ExecutionIdentity role = new ExecutionIdentity(new CallerArns(ROLE, ROLE), CallerContext.of(List.of()));
        when(roleAuthorizer.captureCaller(ACCOUNT, "aws-cn")).thenReturn(caller);
        when(roleAuthorizer.executionIdentity(ROLE, ACCOUNT, null, "aws-cn", caller)).thenReturn(role);
        AtomicReference<ExecutionIdentity> ranAs = new AtomicReference<>();

        Thread worker = new Thread(operationCaller.asRequested(ROLE, ACCOUNT, "cn-north-1")
                .apply(() -> ranAs.set(CloudFormationExecutionScope.checked().orElseThrow())));
        worker.start();
        worker.join();

        assertEquals(role, ranAs.get());
        assertTrue(CloudFormationExecutionScope.checked().isEmpty());
    }
}
