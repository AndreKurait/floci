package io.floci.aws.services.appconfig;

import io.floci.aws.config.ClockProducer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.services.appconfig.model.Application;
import io.floci.aws.services.appconfig.model.ConfigurationSession;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.TestTime;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AppConfigDataServiceTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** Only a test stands in for it: the clock Floci times a session's poll interval by is the system's. */
    @Test
    void theDataPlaneTimesPollIntervalsByTheSystemClock() {
        assertEquals(Clock.systemUTC(), new ClockProducer().appConfigDataClock());
    }

    @Test
    void concurrentPollsConsumeAConfigurationTokenOnlyOnce() throws Exception {
        InMemoryStorageFactory factory = new InMemoryStorageFactory("000000000000");
        AppConfigService appConfig = mock(AppConfigService.class);
        RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
        AppConfigDataService service = new AppConfigDataService(factory, appConfig, MAPPER, regions);
        StorageBackend<String, ConfigurationSession> sessions = new RegionScopedStorage<>(factory, regions, "appconfigdata",
                "appconfigdata-sessions.json", new TypeReference<Map<String, ConfigurationSession>>() {});
        ConfigurationSession session = new ConfigurationSession();
        session.setApplicationId("app");
        session.setEnvironmentId("env");
        session.setConfigurationProfileId("profile");
        session.setCurrentToken("initial");
        sessions.put("initial", session);
        ConfigurationSession otherSession = new ConfigurationSession();
        otherSession.setApplicationId("app");
        otherSession.setEnvironmentId("env");
        otherSession.setConfigurationProfileId("profile");
        otherSession.setCurrentToken("other");
        sessions.put("other", otherSession);

        CountDownLatch firstReadToken = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        // A poll reads the IDs its session stored as IDs: the application, then the environment, which the first
        // poll holds here while the second comes in.
        when(appConfig.findApplication("app")).thenReturn(Optional.of(new Application()));
        Environment environment = new Environment();
        environment.setApplicationId("app");
        doAnswer(invocation -> {
            if (first.compareAndSet(true, false)) {
                firstReadToken.countDown();
                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
            }
            return Optional.of(environment);
        }).when(appConfig).findEnvironment("env");

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<Object> firstCall = pool.submit(() -> pollOrError(service));
            assertTrue(firstReadToken.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            Future<Object> secondCall = pool.submit(() -> {
                secondThread.set(Thread.currentThread());
                return pollOrError(service);
            });
            awaitBlockedOrDone(secondThread, secondCall);
            assertTrue(secondCall.isDone() || (secondThread.get() != null
                    && secondThread.get().getState() == Thread.State.BLOCKED), "second poll overlaps the first");
            Future<AppConfigDataService.ConfigurationData> otherCall = pool.submit(
                    () -> service.getLatestConfiguration("other"));
            assertInstanceOf(AppConfigDataService.ConfigurationData.class, otherCall.get(5, TimeUnit.SECONDS));
            releaseFirst.countDown();

            List<Object> results = List.of(firstCall.get(5, TimeUnit.SECONDS), secondCall.get(5, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter(AppConfigDataService.ConfigurationData.class::isInstance).count());
            assertEquals(1, results.stream().filter(AwsException.class::isInstance).count());
            AwsException rejected = (AwsException) results.stream().filter(AwsException.class::isInstance)
                    .findFirst().orElseThrow();
            assertEquals("BadRequestException", rejected.getErrorCode());
            assertEquals("Invalid configuration token", rejected.getMessage());
            assertEquals(400, rejected.getHttpStatus());
            AppConfigDataService.ConfigurationData accepted = (AppConfigDataService.ConfigurationData) results.stream()
                    .filter(AppConfigDataService.ConfigurationData.class::isInstance).findFirst().orElseThrow();
            assertTrue(sessions.get("initial").isEmpty());
            assertTrue(sessions.get(accepted.nextPollConfigurationToken()).isPresent());
            assertEquals("BadRequestException", assertThrows(AwsException.class,
                    () -> service.getLatestConfiguration("initial")).getErrorCode());
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    private static Object pollOrError(AppConfigDataService service) {
        try {
            return service.getLatestConfiguration("initial");
        } catch (AwsException e) {
            return e;
        }
    }

    @Test
    void transformFeatureFlagsProducesRetrievalTimeValues() throws Exception {
        byte[] deploymentContent = """
                {
                  "flags": {
                    "enabled": {"name": "enabled"},
                    "disabled": {"name": "disabled"}
                  },
                  "values": {
                    "enabled": {
                      "enabled": true,
                      "number": 0,
                      "beta": false,
                      "empty": "",
                      "choices": [],
                      "details": {"tier": "gold"},
                      "_createdAt": "created",
                      "_updatedAt": "updated"
                    },
                    "disabled": {"enabled": false, "secret": "must-not-leak"}
                  },
                  "version": "1"
                }
                """.getBytes(StandardCharsets.UTF_8);

        byte[] retrievalContent = AppConfigDataService.transformFeatureFlags(deploymentContent, MAPPER);

        assertEquals(MAPPER.readTree("""
                {
                  "enabled": {
                    "enabled": true,
                    "number": 0,
                    "beta": false,
                    "empty": "",
                    "choices": [],
                    "details": {"tier": "gold"}
                  },
                  "disabled": {"enabled": false}
                }
                """), MAPPER.readTree(retrievalContent));
    }

    @Test
    void transformFeatureFlagsPreservesWholeMultiVariantDocument() {
        byte[] content = """
                {"values":{"basic":{"enabled":true},"variant":{"enabled":true,"_variants":[]}}}
                """.getBytes(StandardCharsets.UTF_8);

        assertArrayEquals(content, AppConfigDataService.transformFeatureFlags(content, MAPPER));
    }

    @Test
    void transformFeatureFlagsPreservesInvalidDocuments() {
        List<String> documents = List.of(
                "{not-json",
                "[]",
                "{}",
                "{\"values\":[]}",
                "{\"values\":{\"flag\":true}}",
                "{\"values\":{\"flag\":{}}}",
                "{\"values\":{\"flag\":{\"enabled\":\"true\"}}}");

        for (String document : documents) {
            byte[] content = document.getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(content, AppConfigDataService.transformFeatureFlags(content, MAPPER));
        }
    }

    /**
     * A session that requires a poll interval refuses the token a served poll handed back until that interval has
     * passed, as AWS refuses it ("Request too early", Reason InvalidParameters, Problem PollIntervalNotSatisfied), and
     * the refusal does not spend the token.
     */
    @Test
    void aSessionRequiringAPollIntervalRefusesItsNextTokenUntilTheIntervalHasPassed() {
        TestTime time = TestTime.create();
        AppConfigDataService service = pollingService(time, true);

        String next = service.getLatestConfiguration("initial").nextPollConfigurationToken();
        time.advance(Duration.ofSeconds(59));
        AwsException early = assertThrows(AwsException.class, () -> service.getLatestConfiguration(next));

        assertEquals("BadRequestException", early.getErrorCode());
        assertEquals("Request too early", early.getMessage());
        assertEquals(400, early.getHttpStatus());
        assertEquals(Map.of("Reason", "InvalidParameters", "Details", Map.of("InvalidParameters",
                Map.of("ConfigurationToken", Map.of("Problem", "PollIntervalNotSatisfied")))), early.getExtendedData());
        time.advance(Duration.ofSeconds(1));
        assertEquals(60, service.getLatestConfiguration(next).nextPollIntervalInSeconds());
    }

    /** A session started without RequiredMinimumPollIntervalInSeconds is not floored, as on AWS. */
    @Test
    void aSessionWithoutARequiredPollIntervalIsPolledAgainAtOnce() {
        AppConfigDataService service = pollingService(TestTime.create(), false);

        String next = service.getLatestConfiguration("initial").nextPollConfigurationToken();

        assertEquals(15, service.getLatestConfiguration(next).nextPollIntervalInSeconds());
    }

    /** A service holding one session on token {@code initial}, requiring a 60 s interval when {@code required}. */
    private static AppConfigDataService pollingService(TestTime time, boolean required) {
        InMemoryStorageFactory factory = new InMemoryStorageFactory("000000000000");
        AppConfigService appConfig = mock(AppConfigService.class);
        RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
        AppConfigDataService service = new AppConfigDataService(factory, appConfig, MAPPER, regions, time.clock());
        StorageBackend<String, ConfigurationSession> sessions = new RegionScopedStorage<>(factory, regions, "appconfigdata",
                "appconfigdata-sessions.json", new TypeReference<Map<String, ConfigurationSession>>() {});
        ConfigurationSession session = new ConfigurationSession();
        session.setApplicationId("app");
        session.setEnvironmentId("env");
        session.setConfigurationProfileId("profile");
        session.setCurrentToken("initial");
        if (required) {
            session.setRequiredMinimumPollIntervalInSeconds(60);
            session.setPollIntervalRequired(true);
        }
        sessions.put("initial", session);
        when(appConfig.findApplication("app")).thenReturn(Optional.of(new Application()));
        Environment environment = new Environment();
        environment.setApplicationId("app");
        when(appConfig.findEnvironment("env")).thenReturn(Optional.of(environment));
        return service;
    }

    @Test
    void transformFeatureFlagsPreservesNullAndEmptyContent() {
        assertNull(AppConfigDataService.transformFeatureFlags(null, MAPPER));
        assertArrayEquals(new byte[0], AppConfigDataService.transformFeatureFlags(new byte[0], MAPPER));
    }
}
