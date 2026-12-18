package io.floci.aws.services.appconfig;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.DeploymentSummary;
import io.floci.aws.services.appconfig.model.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AppConfigDeploymentLifecycleTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final List<StorageFactory> openFactories = new ArrayList<>();

    @AfterEach
    void closeRemainingFactories() {
        List<Executable> cleanup = openFactories.reversed().stream()
                .<Executable>map(factory -> factory::shutdownAll).toList();
        openFactories.clear();
        assertAll(cleanup);
    }

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"0.001,1800", "0.01,18000", "1.0,1800000"})
    void explicitTimeScalePreservesGrowthBakeAndRequestedMinutes(double scale, long rolloutMillis) {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(factory(),
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class), scale);
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "scaled", "DeploymentDurationInMinutes", 30,
                "FinalBakeTimeInMinutes", 30, "GrowthFactor", 20)).getId();
        Deployment started = deploy(service, scope, "1", strategy);
        int number = started.getDeploymentNumber();
        when(clock.instant()).thenReturn(START.plusMillis(rolloutMillis / 5 - 1));
        assertEquals(0.0f, service.getDeployment(scope.app(), scope.env(), number).getPercentageComplete());
        when(clock.instant()).thenReturn(START.plusMillis(rolloutMillis / 5));
        assertEquals(20.0f, service.getDeployment(scope.app(), scope.env(), number).getPercentageComplete());
        when(clock.instant()).thenReturn(START.plusMillis(rolloutMillis));
        Deployment baking = service.getDeployment(scope.app(), scope.env(), number);
        assertEquals("BAKING", baking.getState());
        assertEquals(30, baking.getDeploymentDurationInMinutes());
        assertEquals(30, baking.getFinalBakeTimeInMinutes());
        when(clock.instant()).thenReturn(START.plusMillis(rolloutMillis * 2));
        Deployment completed = service.getDeployment(scope.app(), scope.env(), number);
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plusMillis(rolloutMillis * 2).toString(), completed.getCompletedAt());
    }

    @Test
    void acceleratedBakeStillRollsBackWhenItsMonitorTrips() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigAlarmMonitor alarms = mock(AppConfigAlarmMonitor.class);
        AppConfigService service = new AppConfigService(factory(),
                new RegionResolver("us-east-1", "000000000000"), clock, alarms,
                mock(AppConfigS3Source.class), 0.001);
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "scaled", "DeploymentDurationInMinutes", 30,
                "FinalBakeTimeInMinutes", 30, "GrowthFactor", 20)).getId();
        Deployment started = deploy(service, scope, "1", strategy);
        when(clock.instant()).thenReturn(START.plusMillis(1800));
        assertEquals("BAKING", service.getDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber()).getState());
        when(alarms.rollbackCause(null)).thenReturn("monitor is ALARM");
        assertEquals("ROLLED_BACK", service.getDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber()).getState());
    }

    @Test
    void tinyPositiveScaleKeepsBothPositivePhases() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(factory(),
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class), Double.MIN_VALUE);
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "scaled", "DeploymentDurationInMinutes", 1,
                "FinalBakeTimeInMinutes", 1, "GrowthFactor", 20)).getId();
        Deployment started = deploy(service, scope, "1", strategy);
        assertEquals("DEPLOYING", started.getState());
        when(clock.instant()).thenReturn(START.plusMillis(1));
        assertEquals("BAKING", service.getDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber()).getState());
        when(clock.instant()).thenReturn(START.plusMillis(2));
        assertEquals("COMPLETE", service.getDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber()).getState());
    }

    @ParameterizedTest
    @ValueSource(doubles = {0, -1, 1.1, Double.NaN, Double.POSITIVE_INFINITY})
    void invalidTimeScaleIsRejectedBeforeOpeningStorage(double scale) {
        assertThrows(IllegalArgumentException.class, () -> new AppConfigService(mock(StorageFactory.class),
                new RegionResolver("us-east-1", "000000000000"), Clock.systemUTC(),
                mock(AppConfigAlarmMonitor.class), mock(AppConfigS3Source.class), scale));
    }

    @ParameterizedTest
    @CsvSource({"30,30", "2,1", "1,0"})
    void configuredRolloutPrecedesFinalBake(int rolloutMinutes, int bakeMinutes) {
        StorageFactory storage = factory();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(storage,
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "gradual", "DeploymentDurationInMinutes", rolloutMinutes,
                "FinalBakeTimeInMinutes", bakeMinutes, "GrowthFactor", 20)).getId();

        Deployment started = deploy(service, scope, "1", strategy);
        assertEquals("DEPLOYING", started.getState());
        assertEquals(0.0f, started.getPercentageComplete());
        assertNull(started.getCompletedAt());
        when(clock.instant()).thenReturn(START.plus(Duration.ofMinutes(rolloutMinutes)).minusMillis(1));
        assertEquals("DEPLOYING", service.getDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber()).getState());

        when(clock.instant()).thenReturn(START.plus(Duration.ofMinutes(rolloutMinutes)));
        Deployment rolledOut = service.getDeployment(scope.app(), scope.env(), started.getDeploymentNumber());
        assertEquals(bakeMinutes == 0 ? "COMPLETE" : "BAKING", rolledOut.getState());
        assertEquals(100.0f, rolledOut.getPercentageComplete());
        if (bakeMinutes > 0) {
            assertNull(rolledOut.getCompletedAt());
            when(clock.instant()).thenReturn(START.plus(Duration.ofMinutes(rolloutMinutes + bakeMinutes))
                    .minusMillis(1));
            assertEquals("BAKING", service.listDeployments(scope.app(), scope.env(), 50, null)
                    .items().getFirst().getState());
        }

        when(clock.instant()).thenReturn(START.plus(Duration.ofHours(2)));
        Deployment completed = service.getDeployment(scope.app(), scope.env(), started.getDeploymentNumber());
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plus(Duration.ofMinutes(rolloutMinutes + bakeMinutes)).toString(),
                completed.getCompletedAt());
        assertEquals("DEPLOYING", started.getState());
        assertEquals(0.0f, started.getPercentageComplete());
        assertNull(started.getCompletedAt());
    }

    @ParameterizedTest
    @CsvSource({
            "LINEAR,20,10,0,0", "LINEAR,20,10,119,0", "LINEAR,20,10,120,20",
            "LINEAR,20,10,599,80", "LINEAR,20,10,600,100",
            "LINEAR,30,10,150,30", "LINEAR,30,10,450,90", "LINEAR,30,10,600,100",
            "EXPONENTIAL,2,7,59,0", "EXPONENTIAL,2,7,60,2", "EXPONENTIAL,2,7,120,4",
            "EXPONENTIAL,2,7,300,32", "EXPONENTIAL,2,7,360,64", "EXPONENTIAL,2,7,420,100"
    })
    void reportsDiscreteGrowthOverTheConfiguredDuration(
            String growthType, float growth, int minutes, int elapsedSeconds, float percentage) {
        StorageFactory storage = factory();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(storage,
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "gradual", "DeploymentDurationInMinutes", minutes,
                "FinalBakeTimeInMinutes", 1, "GrowthFactor", growth, "GrowthType", growthType)).getId();
        Deployment started = deploy(service, scope, "1", strategy);
        when(clock.instant()).thenReturn(START.plusSeconds(elapsedSeconds));

        assertEquals(percentage, service.getDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber()).getPercentageComplete());
        assertEquals(percentage, service.listDeployments(
                scope.app(), scope.env(), 50, null).items().getFirst().getPercentageComplete());
    }

    @ParameterizedTest
    @CsvSource({"LINEAR,60,20", "LINEAR,240,80", "EXPONENTIAL,75,20", "EXPONENTIAL,225,80"})
    void reportedGrowthNeverMovesBackwardsWhenTheClockIsSetBack(String growthType, int elapsedSeconds,
                                                                float percentage) {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(factory(),
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "gradual", "DeploymentDurationInMinutes", 5,
                "FinalBakeTimeInMinutes", 0, "GrowthFactor", 20, "GrowthType", growthType)).getId();
        Deployment started = deploy(service, scope, "1", strategy);
        int number = started.getDeploymentNumber();

        when(clock.instant()).thenReturn(START.plusSeconds(elapsedSeconds));
        service.advanceDeployments();
        assertEquals(percentage, service.getDeployment(scope.app(), scope.env(), number).getPercentageComplete());

        when(clock.instant()).thenReturn(START);
        service.advanceDeployments();
        assertEquals(percentage, service.getDeployment(scope.app(), scope.env(), number).getPercentageComplete());
        assertEquals(percentage, service.listDeployments(
                scope.app(), scope.env(), 50, null).items().getFirst().getPercentageComplete());

        when(clock.instant()).thenReturn(START.plusSeconds(300));
        service.advanceDeployments();
        Deployment completed = service.getDeployment(scope.app(), scope.env(), number);
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plusSeconds(300).toString(), completed.getCompletedAt());
    }

    @Test
    void rolloutAndBakeUseSavedSettingsAfterRestartAndStrategyDeletion() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "gradual", "DeploymentDurationInMinutes", 2,
                "FinalBakeTimeInMinutes", 1, "GrowthFactor", 20)).getId();
        Deployment started = deploy(service, scope, "1", strategy);
        service.deleteDeploymentStrategy(strategy);
        close(first);

        StorageFactory second = factory();
        service = service(second, START.plusSeconds(60));
        Deployment halfway = service.getDeployment(scope.app(), scope.env(), started.getDeploymentNumber());
        assertEquals("DEPLOYING", halfway.getState());
        assertEquals(40.0f, halfway.getPercentageComplete());
        close(second);

        StorageFactory third = factory();
        service = service(third, START.plusSeconds(180));
        Deployment completed = service.getDeployment(scope.app(), scope.env(), started.getDeploymentNumber());
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plusSeconds(180).toString(), completed.getCompletedAt());
    }

    @Test
    void stoppingDuringRolloutRestoresThePreviousVersionAndDoesNotResumeLater() {
        StorageFactory storage = factory();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(storage,
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        deploy(service, scope, "1", scope.fast());
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "gradual", "DeploymentDurationInMinutes", 2,
                "FinalBakeTimeInMinutes", 1, "GrowthFactor", 50)).getId();
        Deployment started = deploy(service, scope, "2", strategy);
        when(clock.instant()).thenReturn(START.plusSeconds(60));

        assertEquals("ROLLED_BACK", service.stopDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber(), false).getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        when(clock.instant()).thenReturn(START.plusSeconds(180));
        assertEquals("ROLLED_BACK", service.getDeployment(
                scope.app(), scope.env(), started.getDeploymentNumber()).getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
    }

    @Test
    void revertRecognizesAnEarlierRolloutThatCompletedWithoutBeingPolled() {
        StorageFactory storage = factory();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(storage,
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        String strategy = service.createDeploymentStrategy(Map.of(
                "Name", "gradual", "DeploymentDurationInMinutes", 1, "GrowthFactor", 50)).getId();
        deploy(service, scope, "1", strategy);
        when(clock.instant()).thenReturn(START.plusSeconds(60));
        Deployment second = deploy(service, scope, "2", scope.fast());

        service.stopDeployment(scope.app(), scope.env(), second.getDeploymentNumber(), true);

        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
    }

    @ParameterizedTest
    @CsvSource({"-1,0,20,LINEAR", "1441,0,20,LINEAR", "0,-1,20,LINEAR", "0,1441,20,LINEAR",
            "1,1,0,LINEAR", "1,1,101,LINEAR", "1,1,NaN,LINEAR", "1,1,20,unknown"})
    void invalidTimingCannotCreateOrChangeAStrategy(int rollout, int bake, float growth, String type) {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        AwsException creation = assertThrows(AwsException.class, () -> service.createDeploymentStrategy(Map.of(
                "Name", "invalid", "DeploymentDurationInMinutes", rollout, "FinalBakeTimeInMinutes", bake,
                "GrowthFactor", growth, "GrowthType", type)));
        assertEquals("BadRequestException", creation.getErrorCode());
        assertThrows(AwsException.class, () -> service.updateDeploymentStrategy(
                scope.fast(), "invalid", rollout, bake, growth, type));
        assertEquals(0, service.getDeploymentStrategy(scope.fast()).getDeploymentDurationInMinutes());
        assertEquals(0, service.getDeploymentStrategy(scope.fast()).getFinalBakeTimeInMinutes());
        assertEquals(100.0f, service.getDeploymentStrategy(scope.fast()).getGrowthFactor());
        assertEquals("LINEAR", service.getDeploymentStrategy(scope.fast()).getGrowthType());
    }

    @Test
    void bakingDeadlineAndRollbackSurviveRestart() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        deploy(service, scope, "1", scope.fast());
        Deployment baking = deploy(service, scope, "2", scope.bake());
        assertEquals("BAKING", baking.getState());
        assertEquals(100.0f, baking.getPercentageComplete());
        close(first);

        StorageFactory second = factory();
        service = service(second, START.plusSeconds(30));
        assertEquals("BAKING", service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber()).getState());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        Deployment stopped = service.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);
        assertEquals("ROLLED_BACK", stopped.getState());
        assertNull(stopped.getCompletedAt());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        close(second);

        StorageFactory third = factory();
        service = service(third, START.plusSeconds(120));
        assertEquals("ROLLED_BACK", service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber()).getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        close(third);
    }

    @ParameterizedTest
    @ValueSource(strings = {"get", "list", "patch", "cloudformation"})
    void environmentResponsesSurviveUnreadableMonitorsWithoutCompletingTheDeployment(String operation) {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigAlarmMonitor alarms = mock(AppConfigAlarmMonitor.class);
        AppConfigService service = new AppConfigService(factory(),
                new RegionResolver("us-east-1", "000000000000"), clock, alarms,
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        Deployment deployment = deploy(service, scope, "1", scope.bake());
        when(alarms.rollbackCause(null)).thenThrow(new AwsException("BadRequestException", "monitor unavailable", 400));
        when(clock.instant()).thenReturn(START.plusSeconds(120));

        String state = switch (operation) {
            case "get" -> environmentState(service, scope);
            case "list" -> listedStates(service, scope).get(scope.env());
            case "patch" -> service.updateEnvironment(scope.app(), scope.env(), Map.of("Name", "renamed")).getState();
            case "cloudformation" -> service.updateEnvironment(scope.app(), scope.env(), "renamed", null, null).getState();
            default -> throw new AssertionError(operation);
        };
        assertEquals("Deploying", state);
        if (operation.equals("patch") || operation.equals("cloudformation")) {
            assertEquals("renamed", service.getEnvironment(scope.app(), scope.env()).getName());
        }
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> service.getDeployment(scope.app(), scope.env(), deployment.getDeploymentNumber())).getErrorCode(),
                "an environment read must not complete a deployment whose monitor is unavailable");
        service.advanceDeployments();
        doReturn("monitor is ALARM").when(alarms).rollbackCause(null);
        service.advanceDeployments();
        assertEquals("RolledBack", environmentState(service, scope));
        assertEquals("ROLLED_BACK", service.getDeployment(scope.app(), scope.env(), deployment.getDeploymentNumber()).getState());
    }

    @ParameterizedTest
    @CsvSource({"true,60", "true,120", "false,60", "false,120"})
    void environmentSnapshotsRetainRestoredConfigurationInEitherDeploymentOrder(boolean newestFirst, long seconds) {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigAlarmMonitor alarms = mock(AppConfigAlarmMonitor.class);
        AppConfigService service = new AppConfigService(factory(),
                new RegionResolver("us-east-1", "000000000000"), clock, alarms,
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        Environment environment = service.getEnvironment(scope.app(), scope.env());
        Deployment older = deploy(service, scope, "1", scope.bake());
        when(clock.instant()).thenReturn(START.plusSeconds(30));
        Deployment newer = deploy(service, scope, "2", scope.bake());
        List<Deployment> snapshots = newestFirst ? List.of(newer, older) : List.of(older, newer);
        when(clock.instant()).thenReturn(START.plusSeconds(seconds));
        when(alarms.rollbackCause(null)).thenReturn("monitor is ALARM");

        Environment response = service.withState(environment, snapshots);

        assertEquals("RolledBack", response.getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(
                scope.app(), scope.env(), older.getDeploymentNumber()).getState());
        assertEquals("ROLLED_BACK", service.getDeployment(
                scope.app(), scope.env(), newer.getDeploymentNumber()).getState());
        assertEquals("RolledBack", environmentState(service, scope));
    }

    @Test
    void environmentStateFollowsItsLatestDeployment() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        String other = service.createEnvironment(scope.app(), Map.of("Name", "other")).getId();
        assertEquals("ReadyForDeployment", environmentState(service, scope));

        Deployment baking = deploy(service, scope, "1", scope.bake());
        assertEquals("Deploying", environmentState(service, scope));
        assertEquals(Map.of(scope.env(), "Deploying", other, "ReadyForDeployment"), listedStates(service, scope),
                "each listed environment follows its own deployments");
        assertEquals("Deploying", service.updateEnvironment(scope.app(), scope.env(), "renamed", null, null).getState(),
                "an update answers the environment as GetEnvironment does");
        assertEquals("Deploying", environmentState(service, scope));
        assertEquals("Deploying", service.updateEnvironment(scope.app(), scope.env(), Map.of("Description", "patched")).getState());
        service.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);
        assertEquals("RolledBack", environmentState(service, scope));

        Deployment completed = deploy(service, scope, "2", scope.fast());
        assertEquals("ReadyForDeployment", environmentState(service, scope));
        assertEquals(Map.of(scope.env(), "ReadyForDeployment", other, "ReadyForDeployment"), listedStates(service, scope));
        service.stopDeployment(scope.app(), scope.env(), completed.getDeploymentNumber(), true);
        assertEquals("Reverted", environmentState(service, scope));

        deploy(service, scope, "1", scope.bake());
        assertEquals("Deploying", environmentState(service, scope));
        deploy(service, scope, "2", scope.fast());
        assertEquals("Deploying", environmentState(service, scope), "the earlier deployment is still baking");
        close(first);

        StorageFactory second = factory();
        service = service(second, START.plusSeconds(120));
        assertEquals("ReadyForDeployment", environmentState(service, scope), "the bake time has passed");
        close(second);
    }

    @Test
    void revertingAfterTheBakeDeadlineKeepsTheCompletionTime() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        Deployment baking = deploy(service, scope, "1", scope.bake());
        close(first);

        AppConfigService restarted = service(factory(), START.plusSeconds(90));
        Deployment reverted = restarted.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);

        assertEquals("REVERTED", reverted.getState());
        assertEquals(START.plusSeconds(60).toString(), reverted.getCompletedAt());
    }

    @Test
    void completionUsesTheDeadlineAndExpiredRevertDoesNotChangeConfiguration() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        Deployment baking = deploy(service, scope, "1", scope.bake());
        close(first);

        StorageFactory second = factory();
        AppConfigService afterDeadline = service(second, START.plus(Duration.ofHours(74)));
        Deployment completed = afterDeadline.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plusSeconds(60).toString(), completed.getCompletedAt());
        assertEquals("COMPLETE", afterDeadline.listDeployments(
                scope.app(), scope.env(), 50, null).items().getFirst().getState());
        AwsException failure = assertThrows(AwsException.class, () -> afterDeadline.stopDeployment(
                scope.app(), scope.env(), baking.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("1", afterDeadline.getActiveVersion(scope.env(), scope.profile()));
        close(second);
    }

    @Test
    void newerDeploymentProtectsItsConfigurationFromAnOlderRevert() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        Deployment first = deploy(service, scope, "1", scope.fast());
        Deployment second = deploy(service, scope, "2", scope.fast());
        DeploymentStopException notLatest = assertThrows(DeploymentStopException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), first.getDeploymentNumber(), true));
        assertEquals(DeploymentStopException.Reason.NOT_LATEST, notLatest.reason());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), second.getDeploymentNumber(), false));
        assertEquals("REVERTED", service.stopDeployment(
                scope.app(), scope.env(), second.getDeploymentNumber(), true).getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        DeploymentStopException repeated = assertThrows(DeploymentStopException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), second.getDeploymentNumber(), true));
        assertEquals(DeploymentStopException.Reason.ALREADY_REVERTED, repeated.reason());
        storage.shutdownAll();
    }

    @Test
    void anExpiredDeploymentHasASpecificStopRejectionAndRemainsActive() {
        StorageFactory storage = factory();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(storage,
                new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        Deployment deployment = deploy(service, scope, "1", scope.fast());
        when(clock.instant()).thenReturn(START.plus(Duration.ofHours(72)).plusNanos(1));

        DeploymentStopException expired = assertThrows(DeploymentStopException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), deployment.getDeploymentNumber(), true));

        assertEquals(DeploymentStopException.Reason.TOO_OLD, expired.reason());
        assertEquals("BadRequestException", expired.getErrorCode());
        assertEquals(400, expired.getHttpStatus());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(
                scope.app(), scope.env(), deployment.getDeploymentNumber()).getState());
    }

    @Test
    void summaryPreservesBakingProgressAfterItsStrategyIsDeleted() {
        StorageFactory storage = factory();
        try {
            AppConfigService service = service(storage, START);
            Scope scope = scope(service);
            deploy(service, scope, "1", scope.bake());
            service.deleteDeploymentStrategy(scope.bake());

            DeploymentSummary summary = service.listDeployments(scope.app(), scope.env(), 50, null).items().getFirst();

            assertEquals("BAKING", summary.getState());
            assertEquals(100.0f, summary.getPercentageComplete());
            assertEquals(1, summary.getFinalBakeTimeInMinutes());
            assertEquals(START.toString(), summary.getStartedAt());
        } finally {
            storage.shutdownAll();
        }
    }

    @Test
    void summaryRetainsCompletionTimeWithSavedStrategySettingsAfterRestart() {
        StorageFactory first = factory();
        Scope scope;
        try {
            AppConfigService service = service(first, START);
            scope = scope(service);
            deploy(service, scope, "1", scope.bake());
            service.deleteDeploymentStrategy(scope.bake());
        } finally {
            first.shutdownAll();
        }
        StorageFactory second = factory();
        try {
            AppConfigService service = service(second, START.plusSeconds(120));
            DeploymentSummary summary = service.listDeployments(scope.app(), scope.env(), 50, null).items().getFirst();

            assertEquals("COMPLETE", summary.getState());
            assertEquals(100.0f, summary.getPercentageComplete());
            assertEquals(1, summary.getFinalBakeTimeInMinutes());
            assertEquals(START.toString(), summary.getStartedAt());
            assertEquals(START.plusSeconds(60).toString(), summary.getCompletedAt());
        } finally {
            second.shutdownAll();
        }
    }

    @Test
    void legacyLifecycleRecordRetainsItsBakeTimeWithoutTheOtherStrategyFields() {
        StorageFactory storage = factory();
        try {
            AppConfigService service = service(storage, START);
            Scope scope = scope(service);
            Deployment deployment = deploy(service, scope, "1", scope.bake());
            deployment.setDeploymentDurationInMinutes(null);
            deployment.setGrowthFactor(null);
            deployment.setGrowthType(null);
            service.deleteDeploymentStrategy(scope.bake());

            DeploymentSummary summary = service.listDeployments(scope.app(), scope.env(), 50, null).items().getFirst();

            assertEquals(1, summary.getFinalBakeTimeInMinutes());
            assertEquals("BAKING", summary.getState());
            assertEquals(100.0f, summary.getPercentageComplete());
        } finally {
            storage.shutdownAll();
        }
    }

    @Test
    void deletedPreviousContentRejectsRevertWithoutChangingEitherStore() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        deploy(service, scope, "1", scope.fast());
        Deployment current = deploy(service, scope, "2", scope.fast());
        service.deleteHostedConfigurationVersion(scope.app(), scope.profile(), 1);

        AwsException failure = assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), current.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertFalse(failure instanceof DeploymentStopException, "Missing content must not permit cleanup to pass.");
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
        assertEquals(START.toString(), current.getCompletedAt());
        close(storage);

        StorageFactory restarted = factory();
        AppConfigService restored = service(restarted, START);
        assertEquals("2", restored.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", restored.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
    }

    @Test
    void rollbackDoesNotMutateAnEarlierDeploymentResponse() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        deploy(service, scope, "1", scope.fast());
        Deployment baking = deploy(service, scope, "2", scope.bake());
        Deployment response = service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        Deployment stopped = service.stopDeployment(scope.app(), scope.env(), baking.getDeploymentNumber(), true);
        assertNotSame(response, stopped);
        assertEquals("BAKING", response.getState());
        assertEquals(100.0f, response.getPercentageComplete());
        assertNull(response.getCompletedAt());
        assertEquals("ROLLED_BACK", stopped.getState());
        assertEquals("1", service.getActiveVersion(scope.env(), scope.profile()));
    }

    @Test
    void completionDoesNotMutateAnEarlierResponseAndListUsesTheNewSnapshot() {
        StorageFactory storage = factory();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(START);
        AppConfigService service = new AppConfigService(storage, new RegionResolver("us-east-1", "000000000000"), clock, mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
        Scope scope = scope(service);
        Deployment baking = deploy(service, scope, "1", scope.bake());
        Deployment response = service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        when(clock.instant()).thenReturn(START.plusSeconds(60));

        assertEquals("COMPLETE", service.listDeployments(scope.app(), scope.env(), 50, null)
                .items().getFirst().getState());
        Deployment completed = service.getDeployment(scope.app(), scope.env(), baking.getDeploymentNumber());
        assertNotSame(response, completed);
        assertEquals("BAKING", response.getState());
        assertNull(response.getCompletedAt());
        assertEquals("COMPLETE", completed.getState());
        assertEquals(START.plusSeconds(60).toString(), completed.getCompletedAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"01", "0001", "+1"})
    void numericPreviousVersionUsesTheHostedStoreIdentity(String previousVersion) {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        seedPreviousVersion(storage, service, scope, previousVersion);
        Deployment current = deploy(service, scope, "2", scope.fast());

        Deployment reverted = service.stopDeployment(scope.app(), scope.env(), current.getDeploymentNumber(), true);
        assertEquals("REVERTED", reverted.getState());
        assertEquals(previousVersion, service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", current.getState());
        close(storage);

        StorageFactory restarted = factory();
        AppConfigService restored = service(restarted, START);
        assertEquals(previousVersion, restored.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("REVERTED", restored.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
    }

    @Test
    void upgradingWithoutAnAllocationCounterReservesADeletedDeployedNumber() {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        deploy(service, scope, "2", scope.fast());
        service.deleteHostedConfigurationVersion(scope.app(), scope.profile(), 2);
        RegionScopedStorage<Integer> counters = new RegionScopedStorage<>(first,
                new RegionResolver("us-east-1", "000000000000"), "appconfig", "appconfig-last-version-numbers.json",
                new TypeReference<>() {});
        counters.clear();
        new RegionScopedStorage<Integer>(first, new RegionResolver("us-east-1", "000000000000"),
                "appconfig", "appconfig-version-counters.json", new TypeReference<>() {}).clear();
        close(first);

        AppConfigService restored = service(factory(), START);
        int replacement = restored.createHostedConfigurationVersion(scope.app(), scope.profile(), new byte[]{3},
                "text/plain", null, "replacement", 1).getVersionNumber();
        assertEquals(3, replacement);
        assertEquals("2", restored.getActiveVersion(scope.env(), scope.profile()));
    }

    @Test
    void aReusedLabelCannotIdentifyTheOriginalTargetOfALegacyRollback() {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        int original = service.createHostedConfigurationVersion(scope.app(), scope.profile(),
                new byte[]{3}, "text/plain", null, "stable", null).getVersionNumber();
        seedPreviousVersion(storage, service, scope, "stable");
        Deployment current = deploy(service, scope, "2", scope.fast());
        service.deleteHostedConfigurationVersion(scope.app(), scope.profile(), original);
        service.createHostedConfigurationVersion(scope.app(), scope.profile(), new byte[]{4}, "text/plain", null, "stable", null);

        AwsException failure = assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), current.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(scope.app(), scope.env(), current.getDeploymentNumber()).getState());
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "2147483648", "", "0003"})
    void unavailablePreviousVersionRejectsRevertWithoutChangingActiveState(String previousVersion) {
        StorageFactory storage = factory();
        AppConfigService service = service(storage, START);
        Scope scope = scope(service);
        seedPreviousVersion(storage, service, scope, previousVersion);
        Deployment current = deploy(service, scope, "2", scope.fast());

        AwsException failure = assertThrows(AwsException.class, () -> service.stopDeployment(
                scope.app(), scope.env(), current.getDeploymentNumber(), true));
        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals("2", service.getActiveVersion(scope.env(), scope.profile()));
        assertEquals("COMPLETE", service.getDeployment(scope.app(), scope.env(),
                current.getDeploymentNumber()).getState());
        assertEquals("COMPLETE", current.getState());
    }

    @ParameterizedTest
    @CsvSource(value = {"7, 7", "0, 0", "null, 1"}, nullValues = "null")
    void legacySummaryKeepsStoredBakeTimeAfterRestart(Integer storedBake, int expectedBake) {
        StorageFactory first = factory();
        AppConfigService service = service(first, START);
        Scope scope = scope(service);
        Deployment deployment = deploy(service, scope, "1", scope.bake());
        deployment.setDeploymentDurationInMinutes(null);
        deployment.setFinalBakeTimeInMinutes(storedBake);
        new AppConfigStorage<Deployment>(first, new RegionResolver("us-east-1", "000000000000"),
                "appconfig", "appconfig-deployments.json", new TypeReference<>() {})
                .put(scope.app() + "::" + scope.env() + "::" + deployment.getDeploymentNumber(), deployment);
        close(first);

        StorageFactory second = factory();
        AppConfigService restarted = service(second, START);
        DeploymentSummary summary = restarted.listDeployments(scope.app(), scope.env(), 50, null).items().getFirst();
        assertEquals(expectedBake, summary.getFinalBakeTimeInMinutes());
        assertEquals(deployment.getDeploymentNumber(), summary.getDeploymentNumber());
        assertEquals(0, summary.getDeploymentDurationInMinutes());
        close(second);
    }

    private void seedPreviousVersion(StorageFactory storage, AppConfigService service, Scope scope,
                                     String version) {
        // These controls exercise history written before hosted selector admission was enforced.
        Deployment previous = new ObjectMapper().convertValue(
                deploy(service, scope, "1", scope.fast()), Deployment.class);
        previous.setConfigurationVersion(version);
        new AppConfigStorage<Deployment>(storage, new RegionResolver("us-east-1", "000000000000"),
                "appconfig", "appconfig-deployments.json", new TypeReference<>() {})
                .put(scope.app() + "::" + scope.env() + "::" + previous.getDeploymentNumber(), previous);
        assertEquals(version, service.getDeployment(scope.app(), scope.env(),
                previous.getDeploymentNumber()).getConfigurationVersion());
    }

    private Scope scope(AppConfigService service) {
        String app = service.createApplication(Map.of("Name", "deployment-lifecycle")).getId();
        String env = service.createEnvironment(app, Map.of("Name", "environment")).getId();
        String profile = service.createConfigurationProfile(app, Map.of("Name", "profile", "LocationUri", "hosted")).getId();
        service.createHostedConfigurationVersion(app, profile, "one".getBytes(StandardCharsets.UTF_8),
                "text/plain", "first");
        service.createHostedConfigurationVersion(app, profile, "two".getBytes(StandardCharsets.UTF_8),
                "text/plain", "second");
        String fast = service.createDeploymentStrategy(Map.of("Name", "fast", "FinalBakeTimeInMinutes", 0)).getId();
        String bake = service.createDeploymentStrategy(Map.of("Name", "bake", "FinalBakeTimeInMinutes", 1)).getId();
        return new Scope(app, env, profile, fast, bake);
    }

    private static String environmentState(AppConfigService service, Scope scope) {
        return service.getEnvironment(scope.app(), scope.env()).getState();
    }

    private static Map<String, String> listedStates(AppConfigService service, Scope scope) {
        return service.listEnvironmentsPage(scope.app(), null, null).items().stream()
                .collect(Collectors.toMap(Environment::getId, Environment::getState));
    }

    private Deployment deploy(AppConfigService service, Scope scope, String version, String strategy) {
        return service.startDeployment(scope.app(), scope.env(), Map.of(
                "ConfigurationProfileId", scope.profile(), "ConfigurationVersion", version,
                "DeploymentStrategyId", strategy));
    }

    private AppConfigService service(StorageFactory storage, Instant time) {
        return new AppConfigService(storage, new RegionResolver("us-east-1", "000000000000"), Clock.fixed(time, ZoneOffset.UTC), mock(AppConfigAlarmMonitor.class),
                mock(AppConfigS3Source.class));
    }

    private StorageFactory factory() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("persistent");
        StorageFactory storage = new StorageFactory(config, access);
        openFactories.add(storage);
        return storage;
    }

    private void close(StorageFactory storage) {
        try {
            storage.shutdownAll();
        } finally {
            openFactories.remove(storage);
        }
    }

    private record Scope(String app, String env, String profile, String fast, String bake) {}
}
