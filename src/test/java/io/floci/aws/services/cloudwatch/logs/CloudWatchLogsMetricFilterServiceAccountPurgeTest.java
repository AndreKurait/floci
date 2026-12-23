package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsMetricFilterRetryTest.FaultStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.services.cloudwatch.logs.PublicationTestSupport.ACCOUNT;
import static io.floci.aws.services.cloudwatch.logs.PublicationTestSupport.GROUP;
import static io.floci.aws.services.cloudwatch.logs.PublicationTestSupport.OTHER_ACCOUNT;
import static io.floci.aws.services.cloudwatch.logs.PublicationTestSupport.REGION;
import static io.floci.aws.services.cloudwatch.logs.PublicationTestSupport.TIME;
import static io.floci.aws.services.cloudwatch.logs.PublicationTestSupport.definition;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Metric samples a closed account's log events produced do not reach the Metrics sink after the account is closed. */
class CloudWatchLogsMetricFilterServiceAccountPurgeTest {
    private final FaultStore sink = new FaultStore();
    private final PublicationTestSupport f = new PublicationTestSupport(sink);

    @AfterEach
    void stop() {
        f.service.stop();
    }

    /** One filter per account, each matching its own ERROR events, with the other account left as the caller. */
    private void filters() {
        f.account.set(ACCOUNT);
        f.put("closed", "ERROR", "3", 7.0);
        f.account.set(OTHER_ACCOUNT);
        f.group(GROUP, REGION);
        f.service.putMetricFilter(definition("other", "ERROR", "3", 7.0), REGION);
    }

    @Test
    void purgeAccount_queuedSamples_areDroppedWhileOtherAccountsKeepTheirs() {
        filters();
        f.account.set(ACCOUNT);
        f.enqueue(TIME, "ERROR", "INFO");
        f.account.set(OTHER_ACCOUNT);
        f.enqueue(TIME, "ERROR", "INFO", "ERROR");
        assertEquals(5, f.service.queuedSamples());

        f.service.purgeAccount(ACCOUNT);

        assertEquals(3, f.service.queuedSamples());
        f.service.publishQueued();
        f.stats("other", TIME, 13, 3);
        f.account.set(ACCOUNT);
        f.stats("closed", TIME, 0, 0);
    }

    @Test
    void purgeAccount_failedSamplesWaitingForRetry_areDroppedWhileOtherAccountsKeepTheirs() {
        filters();
        sink.fail = true;
        f.account.set(ACCOUNT);
        f.ingest(TIME, "ERROR", "INFO");
        f.account.set(OTHER_ACCOUNT);
        f.ingest(TIME, "ERROR");
        assertEquals(3, f.service.pendingSamples());

        f.service.purgeAccount(ACCOUNT);

        assertEquals(1, f.service.pendingSamples());
        sink.fail = false;
        f.service.retryPending();
        assertEquals(0, f.service.pendingSamples());
        f.stats("other", TIME, 3, 1);
        f.account.set(ACCOUNT);
        f.stats("closed", TIME, 0, 0);
    }

    @Test
    void purgeAccount_batchBeingWritten_skipsItsRemainingSamples() {
        filters();
        f.account.set(ACCOUNT);
        AtomicBoolean purged = new AtomicBoolean();
        sink.before = (key, datum) -> {
            if (purged.compareAndSet(false, true)) {
                f.service.purgeAccount(ACCOUNT);
            }
        };

        f.ingest(TIME, "ERROR", "ERROR", "ERROR");

        assertEquals(1, sink.attempts.size(), "only the sample being written when the account was purged");
        assertEquals(0, f.service.queuedSamples());
    }

    @Test
    void purgeAccount_calledAgainOrForUnknownAccount_keepsOtherAccountsSamples() {
        filters();
        f.account.set(OTHER_ACCOUNT);
        f.enqueue(TIME, "ERROR", "ERROR");

        f.service.purgeAccount("999999999999");
        f.service.purgeAccount(ACCOUNT);
        f.service.purgeAccount(ACCOUNT);

        assertEquals(2, f.service.queuedSamples());
        f.service.publishQueued();
        f.stats("other", TIME, 6, 2);
    }
}
