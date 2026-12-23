package io.floci.aws.services.sqs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.LegacyOwnerContract;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** SQS queues, and what they hold, saved before stores kept accounts apart: the queue path in each key names one. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsLegacyOwnerTest extends LegacyOwnerContract {

    private static final String QUEUES = "sqs-queues.json";

    private SqsService service;

    @Override
    protected List<Saved> saved() {
        return List.of(byPath(QUEUES, SqsLegacyOwnerTest::queue),
                byPath("sqs-messages.json", account -> new ArrayList<>(List.of(new Message("stored before")))),
                byPath("sqs-dedup.json", account -> Map.of("once", Instant.now().plusSeconds(300).toEpochMilli())),
                byPath("sqs-dedup-identities.json", account -> Map.of("once", Map.of("messageId", "m-1",
                        "sequenceNumber", "1"))));
    }

    @Override
    protected void start(StorageFactory stores) {
        service = new SqsService(stores, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), regions,
                mock(SnsService.class), Clock.systemUTC(), null, mock(IamService.class));
    }

    @Test
    void aQueueSavedUnderAPathOfTheBaseUrlGoesToTheAccountInItsPath() {
        raw(QUEUES).put(REGION + "::/sqs/" + OWNER + "/orders", queue(OWNER));

        start();

        assertEquals(Set.of(OWNER + "/" + REGION + "::/" + OWNER + "/orders"), raw(QUEUES).keys());
    }

    /** One made before this rule stayed beside the owner's own, where the default account listed it. */
    @Test
    void theDefaultAccountListsNoQueueOfAnotherAccount() {
        raw(QUEUES).put(REGION + "::/" + OWNER + "/orders", queue(OWNER));
        Queue own = queue(OWNER);
        own.setAttributes(Map.of("VisibilityTimeout", "99"));
        raw(QUEUES).put(OWNER + "/" + REGION + "::/" + OWNER + "/orders", own);

        start();

        assertEquals(List.of(), service.listQueues(null, REGION));
        as(OWNER, () -> assertEquals(List.of("99"), service.listQueues(null, REGION).stream()
                .map(queue -> queue.getAttributes().get("VisibilityTimeout")).toList()));
    }

    private static Saved byPath(String file, Function<String, Object> value) {
        return new Saved(file, account -> account, List.of("", "12345", "abcdefghijkl"),
                account -> REGION + "::/" + account + "/orders", value);
    }

    private static Queue queue(String accountId) {
        Queue queue = new Queue("orders", "http://localhost:4566/" + accountId + "/orders");
        queue.setAccountId(accountId);
        return queue;
    }
}
