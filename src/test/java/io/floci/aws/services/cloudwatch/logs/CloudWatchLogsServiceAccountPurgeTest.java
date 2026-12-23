package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a closed account leaves in the Logs service's memory goes with the account; other accounts keep theirs. */
class CloudWatchLogsServiceAccountPurgeTest {
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String GROUP = "/purge/app";
    private static final long EVENT_TIME = 1_700_000_000_000L;

    private final AtomicReference<String> account = new AtomicReference<>(CLOSED);
    private final CloudWatchLogsService service = newService();

    @SuppressWarnings("unchecked")
    private CloudWatchLogsService newService() {
        Instance<RequestContext> contexts = mock(Instance.class);
        RequestContext context = mock(RequestContext.class);
        when(contexts.get()).thenReturn(context);
        when(context.getAccountId()).thenAnswer(call -> account.get());
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenAnswer(call -> account.get());
        when(resolver.getPartition()).thenReturn("aws");
        return new CloudWatchLogsService(aware(contexts), aware(contexts), aware(contexts), aware(contexts),
                aware(contexts), aware(contexts), 100, Integer.MAX_VALUE, resolver, 0L, System::currentTimeMillis);
    }

    private static <V> AccountAwareStorageBackend<V> aware(Instance<RequestContext> contexts) {
        return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), contexts, CLOSED);
    }

    /** The group and streams each account keeps under the same names, with one event in the first stream. */
    private void seed(String accountId, int streams) {
        account.set(accountId);
        service.createLogGroup(GROUP, null, Map.of(), REGION);
        for (int i = 0; i < streams; i++) {
            service.createLogStream(GROUP, "s" + i, REGION);
        }
        service.putLogEvents(GROUP, "s0", List.of(Map.of("timestamp", EVENT_TIME, "message", "hello " + accountId)),
                REGION);
    }

    private String startQuery(String accountId, String queryString) {
        account.set(accountId);
        return service.startQuery(List.of(GROUP), 0, 4_000_000_000L, queryString, null, REGION);
    }

    @Test
    void purgeAccount_completedQuery_isForgottenWhileOtherAccountsKeepTheirs() {
        seed(CLOSED, 1);
        seed(OTHER, 1);
        String closedQuery = startQuery(CLOSED, "fields @message");
        String otherQuery = startQuery(OTHER, "fields @message");
        account.set(CLOSED);
        assertEquals("Complete", service.getQueryResults(closedQuery, REGION).status());

        service.purgeAccount(CLOSED);

        AwsException gone = assertThrows(AwsException.class, () -> service.getQueryResults(closedQuery, REGION));
        assertEquals("ResourceNotFoundException", gone.getErrorCode());
        account.set(OTHER);
        assertEquals(1, service.getQueryResults(otherQuery, REGION).rows().size());
    }

    @Test
    void purgeAccount_queryStartedInAnotherRegion_isForgottenToo() {
        seed(CLOSED, 1);
        account.set(CLOSED);
        service.createLogGroup(GROUP, null, Map.of(), "eu-west-1");
        String regionalQuery = service.startQuery(List.of(GROUP), 0, 4_000_000_000L, "fields @message", null,
                "eu-west-1");
        assertEquals("Complete", service.getQueryResults(regionalQuery, "eu-west-1").status());

        service.purgeAccount(CLOSED);

        assertThrows(AwsException.class, () -> service.getQueryResults(regionalQuery, "eu-west-1"));
    }

    @Test
    void purgeAccount_failedQuery_isForgotten() {
        seed(CLOSED, 1);
        String closedQuery = startQuery(CLOSED, "fields @message | parse @message '*' as x");
        assertEquals("Failed", service.getQueryResults(closedQuery, REGION).status());

        service.purgeAccount(CLOSED);

        assertThrows(AwsException.class, () -> service.getQueryResults(closedQuery, REGION));
    }

    @Test
    void purgeAccount_streamPageSnapshot_cannotBeResumedWhileOtherAccountsKeepTheirs() {
        seed(CLOSED, 3);
        seed(OTHER, 3);
        account.set(CLOSED);
        String closedToken = service.describeLogStreams(GROUP, null, null, false, 1, null, REGION).nextToken();
        account.set(OTHER);
        String otherToken = service.describeLogStreams(GROUP, null, null, false, 1, null, REGION).nextToken();

        service.purgeAccount(CLOSED);

        account.set(CLOSED);
        AwsException expired = assertThrows(AwsException.class,
                () -> service.describeLogStreams(GROUP, null, null, false, 1, closedToken, REGION));
        assertEquals("InvalidParameterException", expired.getErrorCode());
        account.set(OTHER);
        assertEquals(1, service.describeLogStreams(GROUP, null, null, false, 1, otherToken, REGION)
                .logStreams().size());
    }

    @Test
    void purgeAccount_eventIndex_isDroppedWhileOtherAccountsKeepTheirs() {
        seed(CLOSED, 1);
        seed(OTHER, 1);
        assertEquals(1, service.eventIndex(CLOSED).size());
        assertFalse(service.eventIndex(CLOSED).isStale());

        service.purgeAccount(CLOSED);

        assertEquals(0, service.eventIndex(CLOSED).size());
        assertTrue(service.eventIndex(CLOSED).isStale(), "a new index refills from the store on its next write");
        assertEquals(1, service.eventIndex(OTHER).size());
        assertFalse(service.eventIndex(OTHER).isStale());
    }

    @Test
    void purgeAccount_issuedResourcePolicyRevision_isForgottenWhileOtherAccountsKeepTheirs() {
        String closedArn = policyArn(CLOSED);
        String otherArn = policyArn(OTHER);
        seed(CLOSED, 1);
        seed(OTHER, 1);
        String closedFirst = supersede(CLOSED, closedArn);
        String otherFirst = supersede(OTHER, otherArn);
        account.set(CLOSED);
        assertEquals("OperationAbortedException", staleRevision(closedArn, closedFirst).getErrorCode());

        service.purgeAccount(CLOSED);

        account.set(CLOSED);
        assertEquals("InvalidParameterException", staleRevision(closedArn, closedFirst).getErrorCode());
        account.set(OTHER);
        assertEquals("OperationAbortedException", staleRevision(otherArn, otherFirst).getErrorCode());
    }

    @Test
    void purgeAccount_unknownAccountAndRepeat_leaveEverythingAlone() {
        seed(CLOSED, 1);
        String closedQuery = startQuery(CLOSED, "fields @message");

        service.purgeAccount("999999999999");
        assertEquals("Complete", service.getQueryResults(closedQuery, REGION).status());

        service.purgeAccount(CLOSED);
        service.purgeAccount(CLOSED);
        assertThrows(AwsException.class, () -> service.getQueryResults(closedQuery, REGION));
    }

    private static String policyArn(String accountId) {
        return "arn:aws:logs:" + REGION + ":" + accountId + ":log-group:" + GROUP;
    }

    /** Puts a resource policy on the account's group, then replaces it, and returns the replaced revision. */
    private String supersede(String accountId, String arn) {
        account.set(accountId);
        ResourcePolicy first = service.putResourcePolicy(null, "{}", arn, null, REGION);
        service.putResourcePolicy(null, "{\"changed\":true}", arn, first.getRevisionId(), REGION);
        return first.getRevisionId();
    }

    private AwsException staleRevision(String arn, String revision) {
        return assertThrows(AwsException.class, () -> service.putResourcePolicy(null, "{}", arn, revision, REGION));
    }
}
