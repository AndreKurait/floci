package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.testing.LockWaits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecretsManagerEventPublisherAccountPurgeTest {
    private static final String REGION = "us-east-1";
    private static final String CLOSING = "661100000003";
    private static final String OTHER = "661100000004";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CloudTrailService trails = mock(CloudTrailService.class);
    private final EventBridgeService events = mock(EventBridgeService.class);
    private final AtomicReference<String> writer = new AtomicReference<>(CLOSING);
    private final Deque<Runnable> queued = new ArrayDeque<>();
    private SecretsManagerEventPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new SecretsManagerEventPublisher(trails, events, new AccountResolver(CLOSING), mapper,
                queued::addLast);
        when(trails.emitManagementEvent(any())).thenAnswer(call -> Optional.of(mapper.createObjectNode()
                .put("recipientAccountId", writer.get()).put("awsRegion", REGION)));
    }

    @AfterEach
    void stop() {
        publisher.shutdown();
    }

    @Test
    void purgeAccount_dropsTheClosedAccountsQueuedEventsAndKeepsTheOthers() {
        write(CLOSING);
        write(OTHER);

        publisher.purgeAccount(CLOSING);
        queued.forEach(Runnable::run);

        verify(events, never()).publishServiceEvent(anyString(), anyString(), anyString(), eq(arn(CLOSING)), anyString());
        verify(events).publishServiceEvent(anyString(), anyString(), anyString(), eq(arn(OTHER)), eq(REGION));
    }

    @Test
    void purgeAccount_unknownAccountKeepsEveryQueuedEvent() {
        write(CLOSING);
        write(OTHER);

        publisher.purgeAccount("661100000099");
        queued.forEach(Runnable::run);

        verify(events).publishServiceEvent(anyString(), anyString(), anyString(), eq(arn(CLOSING)), eq(REGION));
        verify(events).publishServiceEvent(anyString(), anyString(), anyString(), eq(arn(OTHER)), eq(REGION));
    }

    @Test
    void purgeAccount_anAccountCreatedWithTheSameIdAfterwardsReceivesItsEvents() {
        write(CLOSING);
        publisher.purgeAccount(CLOSING);
        queued.removeFirst().run();
        verify(events, never()).publishServiceEvent(anyString(), anyString(), anyString(), anyString(), anyString());

        write(CLOSING);
        queued.removeFirst().run();

        verify(events).publishServiceEvent(anyString(), anyString(), anyString(), eq(arn(CLOSING)), eq(REGION));
    }

    @Test
    void purgeAccount_waitsForTheClosedAccountsActiveDeliveryBeforeReturning() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        ExecutorService purges = Executors.newSingleThreadExecutor();
        publisher = new SecretsManagerEventPublisher(trails, events, new AccountResolver(CLOSING), mapper, workers);
        CountDownLatch active = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockDeliveriesTo(arn(CLOSING), active, release);
        try {
            write(CLOSING);
            assertTrue(active.await(5, TimeUnit.SECONDS));

            Future<?> purge = purges.submit(() -> publisher.purgeAccount(CLOSING));
            LockWaits.awaitWaitingIn(SecretsManagerEventPublisher.class, "awaitDrained");
            assertFalse(purge.isDone(), "the purge must wait for the closed account's delivery");
            release.countDown();
            purge.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            purges.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void purgeAccount_doesNotWaitForAnotherAccountsActiveDelivery() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        ExecutorService purges = Executors.newSingleThreadExecutor();
        publisher = new SecretsManagerEventPublisher(trails, events, new AccountResolver(CLOSING), mapper, workers);
        CountDownLatch active = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockDeliveriesTo(arn(OTHER), active, release);
        try {
            write(OTHER);
            assertTrue(active.await(5, TimeUnit.SECONDS));

            purges.submit(() -> publisher.purgeAccount(CLOSING)).get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            purges.shutdownNow();
            workers.shutdownNow();
        }
    }

    private void blockDeliveriesTo(String secretArn, CountDownLatch active, CountDownLatch release) {
        doAnswer(call -> {
            active.countDown();
            assertTrue(release.await(15, TimeUnit.SECONDS), "the blocked delivery must be released by the test");
            return null;
        }).when(events).publishServiceEvent(anyString(), anyString(), anyString(), eq(secretArn), anyString());
    }

    private void write(String accountId) {
        writer.set(accountId);
        ObjectNode response = mapper.createObjectNode().put("ARN", arn(accountId));
        publisher.secretWritten("PutSecretValue", mapper.createObjectNode().put("SecretId", arn(accountId)), response,
                REGION, null);
    }

    private static String arn(String accountId) {
        return "arn:aws:secretsmanager:us-east-1:" + accountId + ":secret:example";
    }
}
