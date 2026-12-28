package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.services.appconfig.model.Validator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AppConfigLambdaDeploymentBoundaryTest {
    private static final String ACCOUNT = "111111111111";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:111111111111:function:validator";
    private final LambdaService lambda = mock(LambdaService.class);
    private final ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
    private final ParkingStore<String> active = new ParkingStore<>();
    private final ExecutorService callers = Executors.newFixedThreadPool(2);
    private AppConfigLambdaValidator validator;
    private AppConfigService service;
    private String app;
    private String environment;
    private String profile;
    private String strategy;
    private HostedConfigurationVersion first;
    private HostedConfigurationVersion second;

    @BeforeEach
    void createAnIsolatedHostedDeploymentWithTheActualValidatorOwner() {
        RegionResolver regions = new RegionResolver("us-east-1", ACCOUNT);
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.ALLOW);
        when(lambda.invokeArn(eq(FUNCTION), any(), eq(InvocationType.RequestResponse))).thenReturn(success());
        validator = new AppConfigLambdaValidator(lambda, authorizer, regions,
                Executors.newVirtualThreadPerTaskExecutor(), System::nanoTime, Duration.ofMillis(500), 2);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT)
                .withStore("appconfig-active-configs.json", active);
        Clock clock = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);
        service = new AppConfigService(storage, regions, clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class), validator);
        app = service.createApplication(Map.of("Name", "owned-validator-app")).getId();
        environment = service.createEnvironment(app, Map.of("Name", "owned-environment")).getId();
        profile = service.createConfigurationProfile(app, Map.of(
                "Name", "owned-profile", "LocationUri", "hosted", "Type", "AWS.Freeform",
                "Validators", List.of(Map.of("Type", "LAMBDA", "Content", FUNCTION)))).getId();
        strategy = service.createDeploymentStrategy(Map.of(
                "Name", "owned-strategy", "DeploymentDurationInMinutes", 0,
                "FinalBakeTimeInMinutes", 0, "GrowthFactor", 100, "GrowthType", "LINEAR",
                "ReplicateTo", "NONE")).getId();
        first = service.createHostedConfigurationVersion(app, profile,
                "{\"version\":1}".getBytes(StandardCharsets.UTF_8), "application/json", "first");
        second = service.createHostedConfigurationVersion(app, profile,
                "{\"version\":2}".getBytes(StandardCharsets.UTF_8), "application/json", "second");
    }

    @AfterEach
    void releaseOnlyOwnedInMemoryWorkers() {
        active.release();
        callers.shutdownNow();
        validator.shutdown();
    }

    @Test
    void resetWaitsForTheActiveWriteAfterTimelyValidation() throws Exception {
        active.parkNextWrite();
        Future<Deployment> starting = callers.submit(() -> start(first));
        try {
            assertTrue(active.awaitParked());
            AtomicReference<Thread> resetThread = new AtomicReference<>();
            Future<?> resetting = callers.submit(() -> {
                resetThread.set(Thread.currentThread());
                service.beforeReset();
            });
            awaitBlockedOrDone(resetThread, resetting);
            assertFalse(resetting.isDone(), "Reset cannot pass the actual deployment publication interval");
            assertEquals(Thread.State.BLOCKED, resetThread.get().getState());
            active.release();
            assertEquals(1, starting.get(2, TimeUnit.SECONDS).getDeploymentNumber());
            resetting.get(2, TimeUnit.SECONDS);
            assertEquals(Integer.toString(first.getVersionNumber()), service.getActiveVersion(environment, profile));
            JsonNode before = snapshot();
            clearInvocations(lambda, authorizer);
            assertThrows(AwsException.class, () -> start(second));
            assertEquals(before, snapshot());
            verifyNoInteractions(lambda, authorizer);
            service.afterReset();
            assertEquals(2, start(second).getDeploymentNumber());
        } finally {
            active.release();
            service.afterReset();
        }
    }

    @Test
    void lateSuccessCannotPublishADeploymentOrReplaceActiveContent() throws Exception {
        assertEquals(1, start(first).getDeploymentNumber());
        JsonNode before = snapshot();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(lambda.invokeArn(eq(FUNCTION), any(), eq(InvocationType.RequestResponse))).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return success();
        });
        Future<AwsException> starting = callers.submit(() -> assertThrows(AwsException.class, () -> start(second)));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertTrue(starting.get(3, TimeUnit.SECONDS).getMessage().contains("timed out"));
            assertEquals(before, snapshot(), "All selected state is unchanged when AppConfig returns");
            assertEquals(1, validator.pendingInvocations());
            assertThrows(AwsException.class, validator::checkReset);
        } finally {
            release.countDown();
        }
        awaitDrained();
        assertEquals(before, snapshot(), "The same invocation's late completion cannot write AppConfig state");
        when(lambda.invokeArn(eq(FUNCTION), any(), eq(InvocationType.RequestResponse))).thenReturn(success());
        assertEquals(2, start(second).getDeploymentNumber(), "The refused request did not consume a deployment number");
    }

    @Test
    void aFunctionErrorPreservesEveryHostedAndDeploymentField() {
        assertEquals(1, start(first).getDeploymentNumber());
        JsonNode before = snapshot();
        when(lambda.invokeArn(eq(FUNCTION), any(), eq(InvocationType.RequestResponse))).thenReturn(
                new InvokeResult(200, "Unhandled", "{\"errorMessage\":\"rejected\"}".getBytes(StandardCharsets.UTF_8),
                        null, "owned-error"));
        assertEquals("BadRequestException", assertThrows(AwsException.class, () -> start(second)).getErrorCode());
        assertEquals(before, snapshot());
        when(lambda.invokeArn(eq(FUNCTION), any(), eq(InvocationType.RequestResponse))).thenReturn(success());
        assertEquals(2, start(second).getDeploymentNumber());
    }

    @Test
    void permissionRefusalPreservesDeploymentStateAndDoesNotInvoke() {
        assertEquals(1, start(first).getDeploymentNumber());
        JsonNode before = snapshot();
        clearInvocations(lambda);
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.DENY);
        assertEquals("BadRequestException", assertThrows(AwsException.class, () -> start(second)).getErrorCode());
        assertEquals(before, snapshot());
        verifyNoInteractions(lambda);
    }

    @Test
    void nativeValidatorUpdateWaitsForTheDeploymentsPublicationThenAppliesToTheNextValidation()
            throws Exception {
        // An update made while the old validator still runs is a conflict: ConfigurationValidatorsTest has that case.
        String oldFunction = "arn:aws:lambda:us-east-1:111111111111:function:old-validator";
        String newFunction = "arn:aws:lambda:us-east-1:111111111111:function:new-validator";
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        RegionResolver regions = new RegionResolver("us-east-1", ACCOUNT);
        ParkingStore<String> parkedActive = new ParkingStore<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch releaseValidation = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        ExecutorService invocations = Executors.newVirtualThreadPerTaskExecutor();
        AppConfigLambdaValidator slowValidator = new AppConfigLambdaValidator(lambda, authorizer, regions,
                invocations, System::nanoTime, Duration.ofSeconds(30), 2);
        try {
            when(lambda.invokeArn(eq(oldFunction), any(), eq(InvocationType.RequestResponse))).thenReturn(success());
            when(lambda.invokeArn(eq(newFunction), any(), eq(InvocationType.RequestResponse))).thenReturn(success());
            InMemoryStorageFactory ownStorage = new InMemoryStorageFactory(ACCOUNT)
                    .withStore("appconfig-active-configs.json", parkedActive);
            Clock clock = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);
            AppConfigService own = new AppConfigService(ownStorage, regions, clock,
                    mock(AppConfigAlarmMonitor.class), mock(AppConfigS3Source.class), slowValidator);
            String ownApp = own.createApplication(Map.of("Name", "owned-validator-update-app")).getId();
            String ownEnvironment = own.createEnvironment(ownApp, Map.of("Name", "owned-environment")).getId();
            ConfigurationProfile original = own.createConfigurationProfile(ownApp, Map.of(
                    "Name", "owned-profile", "Description", "preserved", "LocationUri", "hosted",
                    "Type", "AWS.Freeform",
                    "Validators", List.of(Map.of("Type", "LAMBDA", "Content", oldFunction))));
            String ownProfile = original.getId();
            String ownStrategy = own.createDeploymentStrategy(Map.of(
                    "Name", "owned-immediate-strategy", "DeploymentDurationInMinutes", 0,
                    "FinalBakeTimeInMinutes", 0, "GrowthFactor", 100, "GrowthType", "LINEAR",
                    "ReplicateTo", "NONE")).getId();
            HostedConfigurationVersion one = own.createHostedConfigurationVersion(ownApp, ownProfile,
                    "{\"version\":1}".getBytes(StandardCharsets.UTF_8), "application/json", "first");
            HostedConfigurationVersion two = own.createHostedConfigurationVersion(ownApp, ownProfile,
                    "{\"version\":2}".getBytes(StandardCharsets.UTF_8), "application/json", "second");
            assertEquals(1, startOn(own, ownApp, ownEnvironment, ownProfile, ownStrategy, one).getDeploymentNumber());
            assertEquals(Integer.toString(one.getVersionNumber()), own.getActiveVersion(ownEnvironment, ownProfile));
            JsonNode firstDeploymentBefore = mapper.valueToTree(own.getDeployment(ownApp, ownEnvironment, 1));
            JsonNode hostedBefore = hostedVersions(own, ownApp, ownProfile);
            ObjectNode expectedProfile = mapper.valueToTree(original);
            expectedProfile.set("Validators", mapper.valueToTree(List.of(new Validator("LAMBDA", newFunction))));
            Map<String, String> activeBefore = rawActiveSnapshot(parkedActive);
            assertEquals(List.of(Integer.toString(one.getVersionNumber())), List.copyOf(activeBefore.values()));
            awaitDrained(slowValidator);
            clearInvocations(lambda);

            when(lambda.invokeArn(eq(oldFunction), any(), eq(InvocationType.RequestResponse))).thenAnswer(call -> {
                entered.countDown();
                assertTrue(releaseValidation.await(20, TimeUnit.SECONDS), "test released the old validator");
                return success();
            });
            parkedActive.parkNextWrite();
            AtomicReference<Thread> deploymentThread = new AtomicReference<>();
            Future<Deployment> starting = workers.submit(() -> {
                deploymentThread.set(Thread.currentThread());
                return startOn(own, ownApp, ownEnvironment, ownProfile, ownStrategy, two);
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS), "deployment entered the old Lambda declaration");
            assertEquals(1, slowValidator.pendingInvocations());
            assertEquals(List.of(new Validator("LAMBDA", oldFunction)),
                    own.getConfigurationProfile(ownApp, ownProfile).getValidators());
            assertEquals(activeBefore, rawActiveSnapshot(parkedActive),
                    "pending validation kept the previous active version");
            assertEquals(hostedBefore, hostedVersions(own, ownApp, ownProfile));
            verify(lambda, never()).invokeArn(eq(newFunction), any(), eq(InvocationType.RequestResponse));

            releaseValidation.countDown();
            assertTrue(parkedActive.awaitParked(),
                    "validated deployment reached the actual active-store publication");
            assertFalse(starting.isDone());
            AtomicReference<Thread> updateThread = new AtomicReference<>();
            AtomicReference<String> activeWhenUpdateReturned = new AtomicReference<>();
            Future<ConfigurationProfile> updating = workers.submit(() -> {
                updateThread.set(Thread.currentThread());
                ConfigurationProfile updated = own.updateConfigurationProfile(ownApp, ownProfile,
                        Map.of("Validators", List.of(Map.of("Type", "LAMBDA", "Content", newFunction))));
                activeWhenUpdateReturned.set(own.getActiveVersion(ownEnvironment, ownProfile));
                return updated;
            });
            assertBlockedOnService(updateThread, updating, deploymentThread, own);
            assertEquals(List.of(new Validator("LAMBDA", oldFunction)),
                    own.getConfigurationProfile(ownApp, ownProfile).getValidators());
            assertEquals(activeBefore, rawActiveSnapshot(parkedActive),
                    "active replacement is still parked before its write");
            assertEquals(hostedBefore, hostedVersions(own, ownApp, ownProfile));
            parkedActive.release();

            Deployment published = starting.get(5, TimeUnit.SECONDS);
            ConfigurationProfile updated = updating.get(5, TimeUnit.SECONDS);
            String secondVersion = Integer.toString(two.getVersionNumber());
            assertEquals(2, published.getDeploymentNumber());
            assertEquals("COMPLETE", published.getState());
            assertEquals(secondVersion, published.getConfigurationVersion());
            assertEquals(secondVersion, activeWhenUpdateReturned.get());
            assertEquals(secondVersion, own.getActiveVersion(ownEnvironment, ownProfile));
            assertEquals(expectedProfile, mapper.valueToTree(updated));
            assertEquals(expectedProfile, mapper.valueToTree(own.getConfigurationProfile(ownApp, ownProfile)));
            assertEquals(List.of(new Validator("LAMBDA", oldFunction)), original.getValidators());
            assertEquals(hostedBefore, hostedVersions(own, ownApp, ownProfile),
                    "both prior hosted byte arrays are intact");
            assertEquals(firstDeploymentBefore, mapper.valueToTree(own.getDeployment(ownApp, ownEnvironment, 1)));
            verify(lambda, times(1)).invokeArn(eq(oldFunction), any(), eq(InvocationType.RequestResponse));
            verify(lambda, never()).invokeArn(eq(newFunction), any(), eq(InvocationType.RequestResponse));
            awaitDrained(slowValidator);

            JsonNode beforeNextValidation = mapper.valueToTree(own.getDeployment(ownApp, ownEnvironment, 2));
            own.validateConfiguration(ownApp, ownProfile, secondVersion);
            verify(lambda, times(1)).invokeArn(eq(oldFunction), any(), eq(InvocationType.RequestResponse));
            verify(lambda, times(1)).invokeArn(eq(newFunction), any(), eq(InvocationType.RequestResponse));
            assertEquals(beforeNextValidation, mapper.valueToTree(own.getDeployment(ownApp, ownEnvironment, 2)),
                    "the new declaration validates without changing the published deployment");
            assertEquals(secondVersion, own.getActiveVersion(ownEnvironment, ownProfile));
            assertEquals(hostedBefore, hostedVersions(own, ownApp, ownProfile));
        } finally {
            releaseValidation.countDown();
            parkedActive.release();
            workers.shutdownNow();
            slowValidator.shutdown();
            assertAll(
                    () -> assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS), "both owned callers drained"),
                    () -> assertTrue(invocations.awaitTermination(5, TimeUnit.SECONDS),
                            "owned Lambda workers drained"),
                    () -> assertEquals(0, slowValidator.pendingInvocations(),
                            "no validator invocation owner remains"));
        }
    }

    private static void assertBlockedOnService(AtomicReference<Thread> waitingThread, Future<?> waiting,
                                               AtomicReference<Thread> ownerThread, AppConfigService expected)
            throws InterruptedException {
        awaitBlockedOrDone(waitingThread, waiting);
        assertFalse(waiting.isDone(), "the concurrent operation must wait for the service monitor");
        Thread waiter = waitingThread.get();
        Thread owner = ownerThread.get();
        assertNotNull(waiter);
        assertNotNull(owner);
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(waiter.threadId());
        assertNotNull(info);
        assertEquals(Thread.State.BLOCKED, info.getThreadState());
        assertEquals(owner.threadId(), info.getLockOwnerId(), "the first caller owns the blocking monitor");
        assertNotNull(info.getLockInfo());
        assertEquals(AppConfigService.class.getName(), info.getLockInfo().getClassName());
        assertEquals(System.identityHashCode(expected), info.getLockInfo().getIdentityHashCode(),
                "the waiter is blocked on this exact AppConfig service");
    }

    private static Deployment startOn(AppConfigService target, String targetApp, String targetEnvironment,
                                      String targetProfile, String targetStrategy,
                                      HostedConfigurationVersion version) {
        return target.startDeployment(targetApp, targetEnvironment, Map.of(
                "ConfigurationProfileId", targetProfile,
                "ConfigurationVersion", Integer.toString(version.getVersionNumber()),
                "DeploymentStrategyId", targetStrategy));
    }

    private static Map<String, String> rawActiveSnapshot(ParkingStore<String> parked) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : parked.keys()) {
            values.put(key, parked.get(key).orElseThrow());
        }
        return values;
    }

    private static JsonNode hostedVersions(AppConfigService target, String targetApp, String targetProfile) {
        // Materialize binary content as wire JSON rather than identity-based embedded byte arrays.
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        return mapper.readTree(mapper.writeValueAsBytes(
                target.listHostedConfigurationVersions(targetApp, targetProfile).stream()
                        .map(version -> target.getHostedConfigurationVersion(
                                targetApp, targetProfile, version.getVersionNumber())).toList()));
    }

    private static void awaitDrained(AppConfigLambdaValidator drained) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (drained.pendingInvocations() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(0, drained.pendingInvocations());
    }

    private Deployment start(HostedConfigurationVersion version) {
        return service.startDeployment(app, environment, Map.of(
                "ConfigurationProfileId", profile, "ConfigurationVersion", Integer.toString(version.getVersionNumber()),
                "DeploymentStrategyId", strategy));
    }

    private JsonNode snapshot() {
        AppConfigService.DeploymentPage deployments = service.listDeployments(app, environment, 50, null);
        assertNull(deployments.nextToken());
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("applications", service.listApplications());
        state.put("environments", service.listEnvironments(app));
        state.put("profiles", service.listConfigurationProfiles(app));
        state.put("strategies", service.listDeploymentStrategies());
        state.put("versions", service.listHostedConfigurationVersions(app, profile));
        state.put("first", service.getHostedConfigurationVersion(app, profile, first.getVersionNumber()));
        state.put("second", service.getHostedConfigurationVersion(app, profile, second.getVersionNumber()));
        state.put("deployments", deployments.items().stream()
                .map(item -> service.getDeployment(app, environment, item.getDeploymentNumber())).toList());
        String activeVersion = service.getActiveVersion(environment, profile);
        state.put("activeVersion", activeVersion);
        state.put("activeContent", activeVersion == null ? null : service.getHostedConfigurationVersion(
                app, profile, Integer.parseInt(activeVersion)));
        // Materialize binary content as wire JSON rather than identity-based embedded byte arrays.
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        return mapper.readTree(mapper.writeValueAsBytes(state));
    }

    private void awaitDrained() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (validator.pendingInvocations() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(0, validator.pendingInvocations());
        assertDoesNotThrow(validator::checkReset);
    }

    private static InvokeResult success() {
        return new InvokeResult(200, null, "false".getBytes(StandardCharsets.UTF_8), null, "owned-success");
    }
}
