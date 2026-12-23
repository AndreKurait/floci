package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An Insights query can be read and stopped only by the account that started it. */
class CloudWatchLogsServiceQueryAccountTest {
    private static final String FIRST = "111111111111";
    private static final String SECOND = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String GROUP = "/queries/app";
    private static final long EVENT_TIME = 1_700_000_000_000L;
    private static final long COMPLETION_DELAY_MS = 60_000L;

    private final AtomicReference<String> account = new AtomicReference<>(FIRST);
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
                aware(contexts), aware(contexts), 100, Integer.MAX_VALUE, resolver, COMPLETION_DELAY_MS,
                () -> EVENT_TIME);
    }

    private static <V> AccountAwareStorageBackend<V> aware(Instance<RequestContext> contexts) {
        return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), contexts, FIRST);
    }

    /** Each account keeps a group of the same name with one event, and starts one query over it. */
    private String startQuery(String accountId) {
        account.set(accountId);
        service.createLogGroup(GROUP, null, Map.of(), REGION);
        service.createLogStream(GROUP, "s0", REGION);
        service.putLogEvents(GROUP, "s0", List.of(Map.of("timestamp", EVENT_TIME, "message", "hello " + accountId)),
                REGION);
        return service.startQuery(List.of(GROUP), 0, 4_000_000_000L, "fields @message", null, REGION);
    }

    private AwsException failureOf(String accountId, Function<String, ?> call, String queryId) {
        account.set(accountId);
        return assertThrows(AwsException.class, () -> call.apply(queryId));
    }

    @Test
    void getQueryResults_queryOfAnotherAccount_answersAsAnUnknownQuery() {
        String firstQuery = startQuery(FIRST);
        startQuery(SECOND);

        AwsException foreign = failureOf(SECOND, service::getQueryResults, firstQuery);
        AwsException unknown = failureOf(SECOND, service::getQueryResults, UUID.randomUUID().toString());

        assertEquals("ResourceNotFoundException", foreign.getErrorCode());
        assertEquals(unknown.getErrorCode(), foreign.getErrorCode());
        assertEquals(unknown.getMessage(), foreign.getMessage());
        assertEquals(unknown.getHttpStatus(), foreign.getHttpStatus());
        account.set(FIRST);
        assertEquals("Running", service.getQueryResults(firstQuery).status());
    }

    @Test
    void stopQuery_queryOfAnotherAccount_answersAsAnUnknownQueryAndLeavesItRunning() {
        String firstQuery = startQuery(FIRST);
        startQuery(SECOND);

        AwsException foreign = failureOf(SECOND, service::stopQuery, firstQuery);
        AwsException unknown = failureOf(SECOND, service::stopQuery, UUID.randomUUID().toString());

        assertEquals("ResourceNotFoundException", foreign.getErrorCode());
        assertEquals(unknown.getErrorCode(), foreign.getErrorCode());
        assertEquals(unknown.getMessage(), foreign.getMessage());
        assertEquals(unknown.getHttpStatus(), foreign.getHttpStatus());
        account.set(FIRST);
        assertEquals("Running", service.getQueryResults(firstQuery).status());
        assertTrue(service.stopQuery(firstQuery), "the owner still stops its own query");
        assertEquals("Cancelled", service.getQueryResults(firstQuery).status());
    }

    @Test
    void queries_sameAccount_readAndStopAsBefore() {
        String firstQuery = startQuery(FIRST);
        String secondQuery = startQuery(SECOND);

        account.set(FIRST);
        assertEquals("Running", service.getQueryResults(firstQuery).status());
        account.set(SECOND);
        assertEquals("Running", service.getQueryResults(secondQuery).status());
        assertTrue(service.stopQuery(secondQuery));
    }
}
