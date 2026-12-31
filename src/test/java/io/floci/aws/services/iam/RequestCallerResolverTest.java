package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.testing.AwsRefusals;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Who a service that decides a resource policy itself takes for the caller. */
class RequestCallerResolverTest {

    private static final String ACCOUNT = "111122223333";

    private final IamService iam = mock(IamService.class);
    private final RequestContext context = new RequestContext();

    @Test
    void aKeyThatNamesNoIdentityIsTheAccountsRootAndASessionThatHasEndedIsRefused() {
        CallerArns user = CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":user/alice", ACCOUNT);
        when(iam.resolveCallerArns("AKIAALICE")).thenReturn(Optional.of(user));
        doThrow(new AwsException("ExpiredTokenException", IamEnforcementFilter.EXPIRED_TOKEN, 403)).when(iam)
                .refuseEndedSession("ASIAENDED");

        assertEquals(user, callerWith("AKIAALICE"));
        assertEquals("arn:aws:iam::" + ACCOUNT + ":root", callerWith(ACCOUNT).callerArn());
        assertEquals("arn:aws:iam::" + ACCOUNT + ":root", callerWith(null).callerArn());
        AwsRefusals.assertRefused("ExpiredTokenException", 403, IamEnforcementFilter.EXPIRED_TOKEN,
                () -> callerWith("ASIAENDED"));
    }

    @SuppressWarnings("unchecked")
    private CallerArns callerWith(String accessKeyId) {
        context.setAccessKeyId(accessKeyId);
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.isResolvable()).thenReturn(true);
        when(contexts.get()).thenReturn(context);
        return new RequestCallerResolver(iam, new RegionResolver("us-east-1", ACCOUNT), contexts).caller();
    }
}
