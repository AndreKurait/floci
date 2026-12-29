package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.amazonmq.AmazonMqConfigurationService.Reservation;
import io.floci.aws.services.amazonmq.model.MqConfiguration;
import io.floci.aws.services.amazonmq.model.MqConfiguration.Revision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmazonMqConfigurationServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private final AtomicInteger ids = new AtomicInteger();
    private StorageBackend<String, JsonNode> rows;
    private AccountAwareStorageBackend<JsonNode> storage;
    private AmazonMqConfigurationService service;

    @BeforeEach
    void setUp() {
        rows = new InMemoryStorage<>();
        storage = new AccountAwareStorageBackend<>(rows, null, ACCOUNT);
        service = service("us-east-1", ACCOUNT);
    }

    @Test
    void aConfigurationABrokerIsBeingCreatedWithIsNotDeletedUntilEveryReservationEnds() {
        String id = create("3.13");
        Reservation first = service.reserve(Map.of("id", id), "3.13");
        try (Reservation second = service.reserve(Map.of("id", id, "revision", 1), "3.13")) {
            assertEquals(Map.of("id", id, "revision", 1), second.reference());
            first.close();
            assertRefused("ConflictException", () -> service.delete(id, held -> false));
        }
        assertRefused("ConflictException", () -> service.delete(id, id::equals));
        service.delete(id, held -> false);
        assertRefused("NotFoundException", () -> service.describe(id));
    }

    @Test
    void sectionsAreRefusedForARabbitMq3BrokerOnly() {
        String id = create("4.2");
        service.update(id, encoded("{{m7g.large.1}}\nvhost_max = 5\n{{m7g.large.1}}"), null);
        assertRefused("BadRequestException", () -> service.reserve(Map.of("id", id), "3.13"));
        service.reserve(Map.of("id", id, "revision", 1), "3.13").close();
        service.reserve(Map.of("id", id), "4.2").close();
        service.delete(id, held -> false);
    }

    @Test
    void aConfigurationHasAtMostThreeHundredRevisions() {
        String id = create("3.13");
        String data = encoded("heartbeat = 60");
        for (int revision = 2; revision <= 300; revision++) {
            service.update(id, data, null);
        }
        assertRefused("BadRequestException", () -> service.update(id, data, null));
        assertEquals(300, service.describe(id).latest().revision());
    }

    @Test
    void theTagsOfACreateAreAuthorizedOnItsArnBeforeAnythingIsStored() {
        AtomicReference<String> asked = new AtomicReference<>();
        assertRefused("AccessDeniedException", () -> service.create("tagged", "RABBITMQ", null, null,
                Map.of("team", "data"), arn -> {
                    asked.set(arn);
                    throw new AwsException("AccessDeniedException", "denied", 403);
                }));
        assertEquals("arn:aws:mq:us-east-1:" + ACCOUNT + ":configuration:" + id(1), asked.get());
        assertTrue(storage.isEmpty());

        MqConfiguration made = service.create("tagged", "RABBITMQ", null, null, Map.of("team", "data"), asked::set);
        assertEquals(made.arn(), asked.get());
        assertEquals(Map.of("team", "data"), service.storedTags(made.arn()));

        asked.set(null);
        service.create("untagged", "RABBITMQ", null, null, Map.of(), asked::set);
        assertEquals(null, asked.get());
    }

    @Test
    void aStackTakesTheRevisionsItAddedOffAgain() {
        String id = create("3.13");
        String data = encoded("heartbeat = 60");
        service.update(id, " " + data + "\n", "kept");
        List<Revision> before = service.describe(id).revisions();
        assertTrue(service.holds(id, data, "kept"));
        assertTrue(service.holds(id, data, null));
        assertFalse(service.holds(id, data, "other"));
        assertFalse(service.holds(id, encoded("heartbeat = 120"), "kept"));

        service.update(id, encoded("heartbeat = 120"), null);
        service.undoUpdate(id, 2, CLOCK.instant());
        assertEquals(before, service.describe(id).revisions());
        service.undoUpdate(id, 2, CLOCK.instant());
        assertEquals(before, service.describe(id).revisions());
        assertEquals(3, service.update(id, data, null).configuration().latest().revision());
    }

    /** A broker outside the stack may name such a revision, and a number that comes free is given out again. */
    @Test
    void aRevisionSomeoneElseAddedStaysAndTheFormerDataComesBackAsANewOne() {
        for (Instant added : Arrays.asList(CLOCK.instant(), null)) {
            String id = create("3.13");
            service.update(id, encoded("heartbeat = 60"), "kept");
            service.update(id, encoded("heartbeat = 120"), null);
            List<Revision> all = service.update(id, encoded("heartbeat = 180"), "theirs").configuration().revisions();

            service.undoUpdate(id, 2, added);

            MqConfiguration undone = service.describe(id);
            assertEquals(all, undone.revisions().subList(0, 4));
            assertEquals(new Revision(5, CLOCK.instant(), "kept", encoded("heartbeat = 60")), undone.latest());
            service.undoUpdate(id, 2, added);
            assertEquals(undone, service.describe(id));
        }
    }

    @Test
    void theFormerDataComesBackAlsoPastTheRevisionsARequestCanReach() {
        String id = create("3.13");
        for (int revision = 2; revision <= 300; revision++) {
            service.update(id, encoded("heartbeat = " + revision), null);
        }
        service.undoUpdate(id, 298, CLOCK.instant());
        assertEquals(new Revision(301, CLOCK.instant(), null, encoded("heartbeat = 298")),
                service.describe(id).latest());
    }

    @Test
    void anotherAccountRegionOrPartitionHasNoneOfThem() {
        IntStream.range(0, 6).forEach(i -> create("3.13"));
        String token = service.list(5, null).nextToken();
        for (AmazonMqConfigurationService other : List.of(service("us-east-1", "111122223333"),
                service("us-west-2", ACCOUNT), service("cn-north-1", ACCOUNT))) {
            assertEquals(List.of(), other.list(5, null).items());
            assertRefused("NotFoundException", () -> other.describe(id(1)));
            assertRefused("BadRequestException", () -> other.list(5, token));
        }
        assertEquals("arn:aws-cn:mq:cn-north-1:" + ACCOUNT + ":configuration:" + id(7), service("cn-north-1", ACCOUNT)
                .create("china", "RABBITMQ", null, null, Map.of(), arn -> { }).arn());
        assertEquals(1, service.list(5, token).items().size());
    }

    @Test
    void updatesAtOnceEachGetARevisionOfTheirOwn() throws Exception {
        String id = create("3.13");
        try (ExecutorService workers = Executors.newFixedThreadPool(4)) {
            List<CompletableFuture<Integer>> updates = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                String data = encoded("heartbeat = " + i);
                updates.add(CompletableFuture.supplyAsync(() -> service.update(id, data, null).configuration().latest()
                        .revision(), workers));
            }
            CompletableFuture.allOf(updates.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
            assertEquals(12, updates.stream().map(CompletableFuture::join).distinct().count());
        }
        List<Revision> revisions = service.describe(id).revisions();
        assertEquals(IntStream.rangeClosed(1, 13).boxed().toList(), revisions.stream().map(Revision::revision).toList());
        assertEquals(13, revisions.stream().map(Revision::data).distinct().count());
    }

    @Test
    void aResetWaitsForACreateThatHasBegunAndRefusesALaterOne() throws Exception {
        CountDownLatch authorizing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            CompletableFuture<MqConfiguration> create = CompletableFuture.supplyAsync(() -> service.create("begun",
                    "RABBITMQ", null, null, Map.of("x", "y"), arn -> {
                        authorizing.countDown();
                        await(release);
                    }), workers);
            await(authorizing);
            CompletableFuture<Void> reset = CompletableFuture.runAsync(service::checkReset, workers);
            assertFalse(reset.isDone());
            release.countDown();
            MqConfiguration begun = create.get(5, TimeUnit.SECONDS);
            reset.get(5, TimeUnit.SECONDS);
            assertEquals(begun, service.describe(begun.id()));
            assertRefused("ServiceUnavailable", () -> create("3.13"));
            assertRefused("ServiceUnavailable", () -> service.update(begun.id(), encoded("heartbeat = 60"), null));
            assertRefused("ServiceUnavailable", () -> service.delete(begun.id(), held -> false));
            assertRefused("ServiceUnavailable", () -> service.changeTags(begun.arn(), tags -> Map.of()));
        } finally {
            release.countDown();
        }
        service.cancelResetCheck();
        create("3.13");
        service.checkReset();
        service.afterReset();
        create("3.13");
    }

    private AmazonMqConfigurationService service(String region, String account) {
        AmazonMqConfigurationStore store = new AmazonMqConfigurationStore(
                new AccountAwareStorageBackend<>(rows, null, account));
        return new AmazonMqConfigurationService(store, new RegionResolver(region, account), CLOCK, () -> id(ids.incrementAndGet()));
    }

    private String create(String version) {
        MqConfiguration created = service.create("orders", "RABBITMQ", version, null, Map.of(), arn -> { });
        return created.id();
    }

    private static String id(int number) {
        return "c-" + new UUID(0, number);
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertRefused(String code, Runnable call) {
        assertEquals(code, assertThrows(AwsException.class, call::run).getErrorCode());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
