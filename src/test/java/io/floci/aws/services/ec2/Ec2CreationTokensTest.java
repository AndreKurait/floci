package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2CreationTokens.Creation;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What {@link Ec2CreationTokens} keeps, compares and forgets, with resources that are only names. */
class Ec2CreationTokensTest {

    private static final String REGION = "us-east-1";

    private final AccountAwareStorageBackend<Creation> store = AccountAwareStorageBackend.inMemory("000000000000");
    private final RegionResolver regionResolver = mock(RegionResolver.class);
    private final Ec2CreationTokens tokens = new Ec2CreationTokens(store, regionResolver);
    private final Set<String> held = ConcurrentHashMap.newKeySet();
    private final AtomicInteger made = new AtomicInteger();

    @BeforeEach
    void account() {
        when(regionResolver.getAccountId()).thenReturn("000000000000");
    }

    @Test
    void aRetryThatIsSignedAnewIsTheSameRequest() {
        MultivaluedMap<String, String> first = request("t", "Name", "a", "X-Amz-Date", "20261229T000000Z");
        MultivaluedMap<String, String> retry = request("t", "Name", "a", "X-Amz-Date", "20261229T000100Z",
                "Signature", "other", "Action", "Make");

        assertEquals("r1", one(first));
        assertEquals("r1", one(retry));
        assertThrows(AwsException.class, () -> one(request("t", "Name", "b")));
    }

    @Test
    void aRequestWithoutATokenMakesItsOwnAndADryRunIsNotKept() {
        assertEquals("r1", one(request(null, "Name", "a")));
        assertEquals("r2", one(request(" ", "Name", "a")));
        assertEquals("r3", one(request("t", "Name", "a", "DryRun", "true")));
        assertEquals("r4", one(request("t", "Name", "a")));
        assertEquals(1, store.keys().size());
    }

    @Test
    void aTokenIsOfItsCallAndRegion() {
        assertEquals("r1", one(request("t", "Name", "a")));
        assertEquals("r2", one("eu-west-1", "Make", request("t", "Name", "a")));
        assertEquals("r3", one(REGION, "MakeOther", request("t", "Name", "b")));
        assertEquals("r1", one(request("t", "Name", "a")));
    }

    @Test
    void theTokenOfAResourceThatIsGoneIsForgotten() {
        one(request("first", "Name", "a"));
        one(request("second", "Name", "b"));
        held.remove("r1");

        one(request("third", "Name", "c"));

        assertEquals(Set.of(REGION + "::Make::second", REGION + "::Make::third"), Set.copyOf(store.keys()));
    }

    @Test
    void whatIsLeftOfAnEarlierRequestIsAnswered() {
        MultivaluedMap<String, String> request = request("t", "Quantity", "2");
        assertEquals(List.of("r1", "r2"), two(request, true));
        held.remove("r1");

        assertEquals(List.of("r2"), two(request, true));
    }

    @Test
    void aRequestCarriedOutInPartMayBeTriedAgain() {
        assertEquals(List.of("r1", "r2"), two(request("t", "Quantity", "2"), false));
        assertEquals(List.of("r3", "r4"), two(request("t", "Quantity", "2"), true));
        assertEquals(List.of("r3", "r4"), two(request("t", "Quantity", "2"), true));
    }

    @Test
    void aTokenIsReadBackAsItWasStored() {
        one(request("t", "Name", "a"));
        Creation stored = store.get(REGION + "::Make::t").orElseThrow();

        Creation loaded = JacksonConfig.jsonMapper().readValue(
                JacksonConfig.jsonMapper().writeValueAsBytes(stored), Creation.class);

        assertEquals(stored, loaded);
        assertEquals(List.of("r1"), loaded.ids());
    }

    @Test
    void aFailedCreateLeavesTheTokenFree() {
        MultivaluedMap<String, String> request = request("t", "Name", "a");
        assertThrows(IllegalStateException.class, () -> tokens.one(REGION, "Make", request, "used", id -> id,
                this::find, () -> {
                    throw new IllegalStateException("no room");
                }));

        assertEquals("r1", one(request));
    }

    @Test
    void theSameRequestTwiceAtOnceMakesOne() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> tokens.one(REGION, "Make",
                request("t", "Name", "a"), "used", id -> id, this::find, () -> {
                    started.countDown();
                    await(finish);
                    return make();
                }));
        await(started);
        CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> one(request("t", "Name", "a")));
        finish.countDown();

        assertEquals("r1", first.get(10, TimeUnit.SECONDS));
        assertEquals("r1", second.get(10, TimeUnit.SECONDS));
        assertEquals(1, made.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("waited 10 seconds");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private String one(MultivaluedMap<String, String> request) {
        return one(REGION, "Make", request);
    }

    private String one(String region, String action, MultivaluedMap<String, String> request) {
        return tokens.one(region, action, request, "used", id -> id, this::find, this::make);
    }

    private List<String> two(MultivaluedMap<String, String> request, boolean complete) {
        return tokens.all(REGION, "Make", request, "used", id -> id, this::find, () -> List.of(make(), make()),
                () -> complete);
    }

    private Optional<String> find(String id) {
        return Optional.of(id).filter(held::contains);
    }

    private String make() {
        String id = "r" + made.incrementAndGet();
        held.add(id);
        return id;
    }

    private static MultivaluedMap<String, String> request(String token, String... parameters) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        if (token != null) {
            request.add("ClientToken", token);
        }
        for (int i = 0; i < parameters.length; i += 2) {
            request.add(parameters[i], parameters[i + 1]);
        }
        return request;
    }
}
