package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Who a service checks for what a stack has it do. */
class CfnOperationCallerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String ROLE = "arn:aws-cn:iam::123456789012:role/provisioner";
    private static final Runnable NOTHING = () -> { };

    private final GetStackOutputRoleAuthorizer roleAuthorizer = mock(GetStackOutputRoleAuthorizer.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final CfnOperationCaller operationCaller = new CfnOperationCaller(roleAuthorizer, enforcement, regions);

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
        verifyNoInteractions(roleAuthorizer);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theRoleBoundaryOfTheCallersDelegationIsReadWithEnforcementOffToo(boolean enforced) {
        when(enforcement.enforces()).thenReturn(enforced);
        when(roleAuthorizer.captureCaller(ACCOUNT, "aws-cn")).thenReturn(new ExecutionIdentity(
                CallerArns.accountRoot("arn:aws-cn:iam::123456789012:root", ACCOUNT), CallerContext.of(List.of()))
                .withRoleBoundary("boundary"));

        assertEquals("boundary", operationCaller.delegatedRoleBoundary(ACCOUNT, "cn-north-1"));
    }

    @Test
    void whatARequestSetsOffRunsAsTheRoleItNamesOnAnotherThread() throws Exception {
        CallerArns requester = CallerArns.accountRoot("arn:aws-cn:iam::123456789012:root", ACCOUNT);
        ExecutionIdentity caller = new ExecutionIdentity(requester, CallerContext.of(List.of()));
        ExecutionIdentity role = new ExecutionIdentity(new CallerArns(ROLE, ROLE), CallerContext.of(List.of()));
        when(roleAuthorizer.captureCaller(ACCOUNT, "aws-cn")).thenReturn(caller);
        when(roleAuthorizer.executionIdentity(ROLE, ACCOUNT, null, "aws-cn", caller.throughCloudControl()))
                .thenReturn(role);
        AtomicReference<ExecutionIdentity> ranAs = new AtomicReference<>();

        Thread worker = new Thread(operationCaller.asRequested(ROLE, ACCOUNT, "cn-north-1")
                .apply(() -> ranAs.set(CloudFormationExecutionScope.checked().orElseThrow())));
        worker.start();
        worker.join();

        assertEquals(role, ranAs.get());
        assertTrue(CloudFormationExecutionScope.checked().isEmpty());
    }

    @Test
    void theCreatorOfWhatAnOperationMakesIsTheUserOrRoleItActsAsWithEnforcementOffToo() {
        when(enforcement.enforces()).thenReturn(false);
        String user = "arn:aws-cn:iam::123456789012:user/jane";

        assertEquals(ROLE, creatorIn(new CallerArns("arn:aws-cn:sts::123456789012:assumed-role/provisioner/s", ROLE,
                CallerArns.TYPE_ASSUMED_ROLE, null, null, false)));
        assertEquals(user, creatorIn(new CallerArns(user, user, CallerArns.TYPE_USER, null, "jane", false)));
        verifyNoInteractions(roleAuthorizer);
    }

    // Catches: a cluster of this account given an administrator of another one, as the administrator of a stack set
    // is where it runs with no execution role; the root of an account can hold no access entry.
    @Test
    void anAccountsRootAPrincipalOfAnotherAccountAndNoOperationAreNoCreator() {
        String foreign = "arn:aws-cn:iam::210987654321:role/administrator";

        assertNull(creatorIn(CallerArns.accountRoot("arn:aws-cn:iam::123456789012:root", ACCOUNT)));
        assertNull(creatorIn(new CallerArns(foreign, foreign, CallerArns.TYPE_ASSUMED_ROLE, null, null, false)));
        assertNull(operationCaller.principalArn());
    }

    private String creatorIn(CallerArns caller) {
        return CloudFormationExecutionScope.call(new ExecutionIdentity(caller, CallerContext.of(List.of())),
                operationCaller::principalArn);
    }
}
