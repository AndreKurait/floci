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

/**
 * An Insights query can be read and stopped only by the account that started it, in the Region it was started in,
 * and the number of queries kept is bounded for each account and Region apart from all the others.
 */
class CloudWatchLogsServiceQueryAccountTest {
    private static final String FIRST = "111111111111";
    private static final String SECOND = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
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

    /** The account has a group of that name in the Region, over which it starts one query. */
    private String startQueryIn(String accountId, String region) {
        account.set(accountId);
        try {
            service.createLogGroup(GROUP, null, Map.of(), region);
        } catch (AwsException alreadyThere) {
            assertEquals("ResourceAlreadyExistsException", alreadyThere.getErrorCode());
        }
        return service.startQuery(List.of(GROUP), 0, 4_000_000_000L, "fields @message", null, region);
    }

    private AwsException failureOf(String accountId, Function<String, ?> call, String queryId) {
        account.set(accountId);
        return assertThrows(AwsException.class, () -> call.apply(queryId));
    }

    @Test
    void getQueryResults_queryOfAnotherAccount_answersAsAnUnknownQuery() {
        String firstQuery = startQuery(FIRST);
        startQuery(SECOND);

        AwsException foreign = failureOf(SECOND, id -> service.getQueryResults(id, REGION), firstQuery);
        AwsException unknown = failureOf(SECOND, id -> service.getQueryResults(id, REGION),
                UUID.randomUUID().toString());

        assertEquals("ResourceNotFoundException", foreign.getErrorCode());
        assertEquals(unknown.getErrorCode(), foreign.getErrorCode());
        assertEquals(unknown.getMessage(), foreign.getMessage());
        assertEquals(unknown.getHttpStatus(), foreign.getHttpStatus());
        account.set(FIRST);
        assertEquals("Running", service.getQueryResults(firstQuery, REGION).status());
    }

    @Test
    void stopQuery_queryOfAnotherAccount_answersAsAnUnknownQueryAndLeavesItRunning() {
        String firstQuery = startQuery(FIRST);
        startQuery(SECOND);

        AwsException foreign = failureOf(SECOND, id -> service.stopQuery(id, REGION), firstQuery);
        AwsException unknown = failureOf(SECOND, id -> service.stopQuery(id, REGION), UUID.randomUUID().toString());

        assertEquals("ResourceNotFoundException", foreign.getErrorCode());
        assertEquals(unknown.getErrorCode(), foreign.getErrorCode());
        assertEquals(unknown.getMessage(), foreign.getMessage());
        assertEquals(unknown.getHttpStatus(), foreign.getHttpStatus());
        account.set(FIRST);
        assertEquals("Running", service.getQueryResults(firstQuery, REGION).status());
        assertTrue(service.stopQuery(firstQuery, REGION), "the owner still stops its own query");
        assertEquals("Cancelled", service.getQueryResults(firstQuery, REGION).status());
    }

    @Test
    void startQuery_oneAccountFillingItsBound_leavesTheQueryOfAnotherAccountInTheRegion() {
        String firstQuery = startQueryIn(FIRST, REGION);
        for (int i = 0; i < CloudWatchLogsService.MAX_STORED_QUERIES * 2; i++) {
            startQueryIn(SECOND, REGION);
        }

        account.set(FIRST);
        assertEquals("Running", service.getQueryResults(firstQuery, REGION).status());
    }

    @Test
    void startQuery_oneRegionFillingItsBound_leavesTheQueryOfTheAccountInAnotherRegion() {
        String euQuery = startQueryIn(FIRST, OTHER_REGION);
        for (int i = 0; i < CloudWatchLogsService.MAX_STORED_QUERIES * 2; i++) {
            startQueryIn(FIRST, REGION);
        }

        assertEquals("Running", service.getQueryResults(euQuery, OTHER_REGION).status());
    }

    @Test
    void startQuery_accountOverItsBoundInARegion_forgetsItsOldestQueryThere() {
        String oldest = startQueryIn(FIRST, REGION);
        String newest = oldest;
        for (int i = 0; i < CloudWatchLogsService.MAX_STORED_QUERIES; i++) {
            newest = startQueryIn(FIRST, REGION);
        }

        assertEquals("ResourceNotFoundException",
                failureOf(FIRST, id -> service.getQueryResults(id, REGION), oldest).getErrorCode());
        assertEquals("Running", service.getQueryResults(newest, REGION).status());
    }

    @Test
    void queries_otherRegionThanTheOneStartedIn_answerAsAnUnknownQuery() {
        String query = startQueryIn(FIRST, REGION);
        startQueryIn(FIRST, OTHER_REGION);

        AwsException read = failureOf(FIRST, id -> service.getQueryResults(id, OTHER_REGION), query);
        AwsException stop = failureOf(FIRST, id -> service.stopQuery(id, OTHER_REGION), query);
        AwsException unknown = failureOf(FIRST, id -> service.getQueryResults(id, OTHER_REGION),
                UUID.randomUUID().toString());

        assertEquals("ResourceNotFoundException", read.getErrorCode());
        assertEquals(unknown.getErrorCode(), stop.getErrorCode());
        assertEquals(unknown.getMessage(), read.getMessage());
        assertEquals(unknown.getMessage(), stop.getMessage());
        assertEquals(unknown.getHttpStatus(), read.getHttpStatus());
        assertEquals("Running", service.getQueryResults(query, REGION).status(), "left running where it started");
        assertTrue(service.stopQuery(query, REGION));
    }

    @Test
    void queries_sameAccount_readAndStopAsBefore() {
        String firstQuery = startQuery(FIRST);
        String secondQuery = startQuery(SECOND);

        account.set(FIRST);
        assertEquals("Running", service.getQueryResults(firstQuery, REGION).status());
        account.set(SECOND);
        assertEquals("Running", service.getQueryResults(secondQuery, REGION).status());
        assertTrue(service.stopQuery(secondQuery, REGION));
    }
}
