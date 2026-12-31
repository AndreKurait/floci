package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.AwsRefusals;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The caller a grant on another account's key is matched against, and the switch into the key owner's account. */
class KmsGrantCallersTest {

    /**
     * A request whose partition nothing set is in the deployment's partition: the account root a grant names in a
     * GovCloud deployment is {@code arn:aws-us-gov:iam::<account>:root}, not the {@code aws} partition's.
     */
    @Test
    @SuppressWarnings("unchecked")
    void unsetRequestPartitionUsesTheDeploymentPartition() {
        RequestContext context = new RequestContext();
        context.setAccountId("000000000312");
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.get()).thenReturn(context);
        Instance<IamService> iam = mock(Instance.class);
        KmsGrantCallers callers = new KmsGrantCallers(contexts, iam,
                new RegionResolver("us-gov-west-1", "000000000312"));

        assertEquals("arn:aws-us-gov:iam::000000000312:root", callers.current().arn());
        assertTrue(callers.current().principals().contains("arn:aws-us-gov:iam::000000000312:root"));
        assertFalse(callers.current().principals().contains("arn:aws:iam::000000000312:root"));

        context.setPartition("aws-cn");
        assertEquals("arn:aws-cn:iam::000000000312:root", callers.current().arn());
    }

    /** The owner's account is the request's only while the call runs, and the caller's again afterwards, failed or not. */
    @Test
    @SuppressWarnings("unchecked")
    void theOwnersAccountIsRestoredAfterTheCallEvenWhenItFails() {
        RequestContext context = new RequestContext();
        context.setAccountId("000000000312");
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.get()).thenReturn(context);
        KmsGrantCallers callers = new KmsGrantCallers(contexts, mock(Instance.class),
                new RegionResolver("us-east-1", "000000000312"));

        assertEquals("000000000311", callers.asAccount("000000000311", context::getAccountId));
        assertEquals("000000000312", context.getAccountId());
        assertThrows(IllegalStateException.class, () -> callers.asAccount("000000000311", () -> {
            throw new IllegalStateException("operation failed");
        }));
        assertEquals("000000000312", context.getAccountId());
    }

    /** A grant names a role session or its role, never the root that a session is not once it has ended. */
    @Test
    @SuppressWarnings("unchecked")
    void aCallerWhoseSessionHasEndedIsRefusedAndNotTheAccountsRoot() {
        RequestContext context = new RequestContext();
        context.setAccountId("000000000312");
        context.setAccessKeyId("ASIAENDED");
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.get()).thenReturn(context);
        IamService iamService = mock(IamService.class);
        doThrow(new AwsException("ExpiredTokenException", IamEnforcementFilter.EXPIRED_TOKEN, 403)).when(iamService)
                .refuseEndedSession("ASIAENDED");
        Instance<IamService> iam = mock(Instance.class);
        when(iam.isResolvable()).thenReturn(true);
        when(iam.get()).thenReturn(iamService);
        KmsGrantCallers callers = new KmsGrantCallers(contexts, iam, new RegionResolver("us-east-1", "000000000312"));

        AwsRefusals.assertRefused("ExpiredTokenException", 403, IamEnforcementFilter.EXPIRED_TOKEN, callers::current);
    }
}
