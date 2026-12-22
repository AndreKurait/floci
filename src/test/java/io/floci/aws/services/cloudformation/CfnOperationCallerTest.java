package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Who a service checks for what a stack has it do. */
class CfnOperationCallerTest {

    private static final String ACCOUNT = "123456789012";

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
    void withEnforcementOffItIsNoneAndNobodyIsLookedUp() {
        when(enforcement.enforces()).thenReturn(false);

        assertNull(operationCaller.caller("cn-north-1"));
        verifyNoInteractions(roleAuthorizer);
    }
}
