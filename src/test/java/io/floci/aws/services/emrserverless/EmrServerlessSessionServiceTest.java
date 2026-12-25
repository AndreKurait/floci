package io.floci.aws.services.emrserverless;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SparkConnectEndpoint;
import io.floci.aws.core.common.SparkConnectTargets;
import io.floci.aws.core.common.docker.ContainerVpcSource.Told;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.WorkloadGroups;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.emrserverless.model.AutoStartConfiguration;
import io.floci.aws.services.emrserverless.model.CreateApplicationRequest;
import io.floci.aws.services.emrserverless.model.InteractiveConfiguration;
import io.floci.aws.services.emrserverless.model.JobDriver;
import io.floci.aws.services.emrserverless.model.NetworkConfiguration;
import io.floci.aws.services.emrserverless.model.Session;
import io.floci.aws.services.emrserverless.model.SessionRecord;
import io.floci.aws.services.emrserverless.model.SessionSummary;
import io.floci.aws.services.emrserverless.model.StartJobRunRequest;
import io.floci.aws.services.emrserverless.model.StartSessionRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.NamedVpcs;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.floci.aws.core.common.docker.ContainerStorageHelper.resourceIdentityLabels;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class EmrServerlessSessionServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/emr-serverless-session";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private EmrServerlessService applications;
    private EmrServerlessJobRunService jobRuns;
    private EmrServerlessSessionService sessions;
    private AccountAwareStorageBackend<SessionRecord> sessionStore;
    private MutableClock clock;
    private IamService iamService;
    private RegionResolver regionResolver;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT_ID);
        clock = new MutableClock();
        regionResolver = new RegionResolver(REGION, ACCOUNT_ID);
        applications = new EmrServerlessService(config, new InMemoryStorageFactory(ACCOUNT_ID), regionResolver, clock);
        iamService = mock(IamService.class);
        when(iamService.resolveCallerArn(any())).thenReturn(Optional.empty());
        jobRuns = new EmrServerlessJobRunService(AccountAwareStorageBackend.inMemory(
                ACCOUNT_ID), applications, iamService, regionResolver, null, objectMapper, 0, clock);
        sessionStore = spy(AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        sessions = new EmrServerlessSessionService(sessionStore, applications,
                jobRuns, iamService, regionResolver, null, objectMapper, clock, "http://localhost:4566/");
    }

    /** The tags of a session are an authorization input: a store that refuses the write leaves the tags. */
    @Test
    void aRefusedTagWriteLeavesTheTagsOfASession() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        StartSessionRequest started = request();
        started.setTags(Map.of("owner", "platform", "env", "prod"));
        Session session = sessions.startSession(applicationId, started);
        EmrServerlessService.ResourceArn resource = applications.resourceArn(session.getArn());
        Map<String, String> tags = Map.of("owner", "platform", "env", "prod");
        assertEquals(tags, sessions.listTags(resource));
        doThrow(new IllegalStateException("the store refused the write")).when(sessionStore).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> sessions.tagResource(resource, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags, sessions.listTags(resource));
        assertThrows(IllegalStateException.class, () -> sessions.untagResource(resource, List.of("owner", "env")));
        assertEquals(tags, sessions.listTags(resource));
    }

    @Test
    void aSessionIsIdleOnceStartedAndKeepsTheDefaultIdleTimeoutOfAnHour() {
        String applicationId = application("emr-7.13.0", "SPARK", true);

        Session session = sessions.startSession(applicationId, request());

        assertEquals("IDLE", session.getState());
        assertEquals(session.getCreatedAt(), session.getStartedAt());
        assertEquals(session.getCreatedAt(), session.getIdleSince());
        assertEquals(60L, session.getIdleTimeoutMinutes());
        assertEquals("emr-7.13.0", session.getReleaseLabel());
        assertEquals(ROLE, session.getExecutionRoleArn());
        assertEquals("arn:aws:iam::000000000000:root", session.getCreatedBy());
        assertEquals("arn:aws:emr-serverless:us-east-1:000000000000:/applications/" + applicationId + "/sessions/"
                + session.getSessionId(), session.getArn());
        assertEquals("STARTED", applications.getApplication(applicationId).getState());
    }

    @Test
    void anIdleSessionEndsOnceItsIdleTimeoutHasPassed() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        StartSessionRequest request = request();
        request.setIdleTimeoutMinutes(30L);
        Session started = sessions.startSession(applicationId, request);

        clock.advance(Duration.ofMinutes(29));
        assertEquals("IDLE", sessions.getSession(applicationId, started.getSessionId()).getState());
        clock.advance(Duration.ofMinutes(1));
        Session ended = sessions.getSession(applicationId, started.getSessionId());

        assertEquals("TERMINATED", ended.getState());
        assertEquals(EmrServerlessSessionService.IDLE_TIMED_OUT, ended.getStateDetails());
        assertEquals(started.getIdleSince().plus(Duration.ofMinutes(30)), ended.getEndedAt());
        assertEquals(30 * 60L, ended.getTotalExecutionDurationSeconds());
        assertNull(ended.getIdleSince());
    }

    @Test
    void aSessionWithNoIdleTimeoutEndsAtItsTwentyFourHours() {
        String applicationId = application("emr-spark-8.0.0", "SPARK", true);
        StartSessionRequest request = request();
        request.setIdleTimeoutMinutes(0L);
        Session started = sessions.startSession(applicationId, request);

        clock.advance(Duration.ofHours(24).minusSeconds(1));
        assertEquals("IDLE", sessions.getSession(applicationId, started.getSessionId()).getState());
        clock.advance(Duration.ofSeconds(1));
        Session ended = sessions.getSession(applicationId, started.getSessionId());

        assertEquals("TERMINATED", ended.getState());
        assertEquals(EmrServerlessSessionService.HARD_LIMIT_REACHED, ended.getStateDetails());
        assertEquals(started.getStartedAt().plus(Duration.ofHours(24)), ended.getEndedAt());
    }

    @Test
    void aSessionIsRefusedWhereTheApplicationCannotHoldOne() {
        assertRefused(application("emr-7.12.0", "SPARK", true), "ValidationException");
        assertRefused(application("emr-6.15.0", "SPARK", true), "ValidationException");
        assertRefused(application("emr-7.13.0", "HIVE", true), "ValidationException");
        assertRefused(application("emr-7.13.0", "SPARK", false), "ValidationException");
        String refused = application("emr-7.13.0", "SPARK", null);
        assertRefused(refused, "ValidationException");
        // Refused before auto-start, which leaves the application as it was.
        assertEquals("CREATED", applications.getApplication(refused).getState());
    }

    @Test
    void aRuntimeConfigurationOfTheWrongShapeIsRefusedAndOneWithoutAClassificationIsInvalid() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        for (Object malformed : List.of("not-a-list", List.of("not-a-configuration"),
                List.of(Map.of("classification", 1)),
                List.of(Map.of("classification", "spark-defaults", "properties", Map.of("spark.a", 1))),
                List.of(Map.of("classification", "spark-defaults", "configurations", "not-a-list")))) {
            StartSessionRequest request = request();
            request.setConfigurationOverrides(Map.of("runtimeConfiguration", malformed));
            AwsException refused = assertThrows(AwsException.class,
                    () -> sessions.startSession(applicationId, request));
            assertEquals("SerializationException", refused.getErrorCode(), String.valueOf(malformed));
        }
        StartSessionRequest unclassified = request();
        unclassified.setConfigurationOverrides(Map.of("runtimeConfiguration",
                List.of(Map.of("properties", Map.of("spark.a", "b")))));
        AwsException invalid = assertThrows(AwsException.class,
                () -> sessions.startSession(applicationId, unclassified));
        assertEquals("ValidationException", invalid.getErrorCode());
        assertTrue(invalid.getMessage().contains("configurationOverrides.runtimeConfiguration.1.member.classification"),
                invalid.getMessage());

        StartSessionRequest valid = request();
        valid.setConfigurationOverrides(Map.of("runtimeConfiguration", List.of(Map.of("classification",
                "spark-defaults", "properties", Map.of("spark.executor.memory", "4g")))));
        assertEquals("IDLE", sessions.startSession(applicationId, valid).getState());
    }

    @Test
    void aStoppedApplicationWithAutoStartOffRefusesASession() {
        CreateApplicationRequest create = applicationRequest("emr-7.13.0", "SPARK", true);
        AutoStartConfiguration autoStart = new AutoStartConfiguration();
        autoStart.setEnabled(false);
        create.setAutoStartConfiguration(autoStart);
        String applicationId = applications.createApplication(create).getApplicationId();

        AwsException refused = assertThrows(AwsException.class,
                () -> sessions.startSession(applicationId, request()));
        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("before a session is started"), refused.getMessage());

        applications.startApplication(applicationId);
        assertEquals("IDLE", sessions.startSession(applicationId, request()).getState());
    }

    @Test
    void anApplicationHoldsAtMostTwentyFiveSessionsThatHaveNotEnded() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        String first = null;
        for (int i = 0; i < EmrServerlessSessionService.MAX_CONCURRENT_SESSIONS; i++) {
            String sessionId = sessions.startSession(applicationId, request()).getSessionId();
            first = first != null ? first : sessionId;
        }

        AwsException refused = assertThrows(AwsException.class,
                () -> sessions.startSession(applicationId, request()));
        assertEquals("ServiceQuotaExceededException", refused.getErrorCode());
        assertEquals(402, refused.getHttpStatus());

        sessions.terminateSession(applicationId, first);
        assertEquals("IDLE", sessions.startSession(applicationId, request()).getState());
    }

    @Test
    void aRetryWithTheSameClientTokenReturnsTheSessionAndADifferentRequestConflicts() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        StartSessionRequest request = request();
        Session started = sessions.startSession(applicationId, request);

        assertEquals(started.getSessionId(), sessions.startSession(applicationId, request).getSessionId());
        request.setName("another");
        AwsException conflict = assertThrows(AwsException.class,
                () -> sessions.startSession(applicationId, request));
        assertEquals("ConflictException", conflict.getErrorCode());
        assertEquals(409, conflict.getHttpStatus());
    }

    @Test
    void stoppingTheApplicationTerminatesItsSessionsThatHaveNotEnded() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        String live = sessions.startSession(applicationId, request()).getSessionId();
        String terminated = sessions.startSession(applicationId, request()).getSessionId();
        sessions.terminateSession(applicationId, terminated);
        Session before = sessions.getSession(applicationId, terminated);

        sessions.stopApplication(applicationId);

        assertEquals("STOPPED", applications.getApplication(applicationId).getState());
        Session stopped = sessions.getSession(applicationId, live);
        assertEquals("TERMINATED", stopped.getState());
        assertEquals(EmrServerlessSessionService.APPLICATION_STOPPED, stopped.getStateDetails());
        assertEquals(before.getEndedAt(), sessions.getSession(applicationId, terminated).getEndedAt());
        assertEquals("", sessions.getSession(applicationId, terminated).getStateDetails());
    }

    @Test
    void aSessionThatHasEndedCannotBeTerminatedNorConnectedTo() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        String sessionId = sessions.startSession(applicationId, request()).getSessionId();
        sessions.terminateSession(applicationId, sessionId);

        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> sessions.terminateSession(applicationId, sessionId)).getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> sessions.sessionEndpoint(applicationId, sessionId)).getErrorCode());
    }

    @Test
    void anEndpointsTokenLastsAnHourAndEachCallGivesANewOne() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        String sessionId = sessions.startSession(applicationId, request()).getSessionId();

        SparkConnectEndpoint endpoint = sessions.sessionEndpoint(applicationId, sessionId);

        // Spark Connect's sc:// URL holds no path, so the endpoint is Floci's address and the token names the session.
        assertEquals("http://localhost:4566", endpoint.url());
        assertEquals(64, endpoint.authToken().length());
        assertTrue(Duration.between(clock.instant(), endpoint.authTokenExpiresAt()).compareTo(Duration.ofMinutes(59))
                > 0);
        assertNotEquals(endpoint.authToken(), sessions.sessionEndpoint(applicationId, sessionId).authToken());
    }

    @Test
    void aCallToASessionWithNoServerIsRefusedAsUnavailableAndAnUnknownTokenNamesNone() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        String sessionId = sessions.startSession(applicationId, request()).getSessionId();
        String token = sessions.sessionEndpoint(applicationId, sessionId).authToken();

        SparkConnectTargets.Route route = sessions.route(token).orElseThrow();

        assertEquals(SparkConnectTargets.Route.UNAVAILABLE, route.status());
        assertEquals(String.format(EmrServerlessSessionService.NO_SERVER, sessionId), route.refusal());
        assertTrue(sessions.route("not-a-token").isEmpty());
        clock.advance(EmrServerlessSessionService.TOKEN_VALIDITY);
        assertEquals(SessionServers.Kind.SPARK_CONNECT.tokenExpired(), sessions.route(token).orElseThrow().refusal());
    }

    @Test
    void sessionsStartedWithinTheSameMillisecondListNewestFirst() {
        EmrServerlessJobRunService jobRuns = new EmrServerlessJobRunService(AccountAwareStorageBackend.inMemory(
                ACCOUNT_ID), applications, iamService, regionResolver, null, objectMapper, 0, clock);
        EmrServerlessSessionService frozen = new EmrServerlessSessionService(AccountAwareStorageBackend.inMemory(
                ACCOUNT_ID), applications, jobRuns, iamService, regionResolver, null, objectMapper,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC), "http://localhost:4566/");
        String applicationId = application("emr-7.13.0", "SPARK", true);
        List<String> started = new ArrayList<>();
        for (int session = 0; session < 12; session++) {
            started.add(frozen.startSession(applicationId, request()).getSessionId());
        }

        List<String> listed = frozen.listSessions(applicationId, null, null, null, null, null).items().stream()
                .map(SessionSummary::getSessionId).toList();

        assertEquals(started.reversed(), listed);
    }

    @Test
    void aRetryIsTheOriginalSessionWhereTheSessionWouldHoldTheSameAndConflictsWhereItWouldNot() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        StartSessionRequest first = request();
        first.setIdleTimeoutMinutes(60L);
        first.setTags(Map.of());
        first.setConfigurationOverrides(Map.of());
        Session original = sessions.startSession(applicationId, first);
        // The session holds the default idle timeout, no tags and no overrides either way.
        StartSessionRequest retry = request();
        retry.setClientToken(first.getClientToken());
        StartSessionRequest emptyTag = request();
        emptyTag.setClientToken(first.getClientToken());
        emptyTag.setTags(Map.of("team", ""));
        StartSessionRequest renamed = request();
        renamed.setClientToken(first.getClientToken());
        renamed.setName("another");

        assertEquals(original.getSessionId(), sessions.startSession(applicationId, retry).getSessionId());
        for (StartSessionRequest conflicting : List.of(emptyTag, renamed)) {
            assertEquals("ConflictException", assertThrows(AwsException.class,
                    () -> sessions.startSession(applicationId, conflicting)).getErrorCode());
        }
    }

    @Test
    void listSessionsFiltersByStateAndGroupsByTheFiltersOrder() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        String older = sessions.startSession(applicationId, request()).getSessionId();
        clock.advance(Duration.ofSeconds(1));
        String newer = sessions.startSession(applicationId, request()).getSessionId();
        clock.advance(Duration.ofSeconds(1));
        String ended = sessions.startSession(applicationId, request()).getSessionId();
        sessions.terminateSession(applicationId, ended);

        assertEquals(List.of(ended, newer, older), ids(sessions.listSessions(applicationId, null, null, null, null,
                null).items()));
        assertEquals(List.of(newer, older), ids(sessions.listSessions(applicationId, List.of("IDLE"), null, null, null,
                null).items()));
        assertEquals(List.of(ended, newer, older), ids(sessions.listSessions(applicationId,
                List.of("TERMINATED", "IDLE"), null, null, null, null).items()));
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> sessions.listSessions(applicationId, List.of("RUNNING"), null, null, null, null))
                .getErrorCode());
    }

    @Test
    void aResourceDashboardIsOnlyForASession() {
        String applicationId = application("emr-7.13.0", "SPARK", true);
        String sessionId = sessions.startSession(applicationId, request()).getSessionId();

        assertEquals(sessionId, sessions.dashboardResource(applicationId, sessionId, "SESSION").getSessionId());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> sessions.dashboardResource(applicationId, sessionId, "JOB_RUN")).getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> sessions.dashboardResource(applicationId, null, null)).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> sessions.dashboardResource(applicationId, "00fmissing", "SESSION")).getErrorCode());
    }

    private void assertRefused(String applicationId, String code) {
        AwsException refused = assertThrows(AwsException.class,
                () -> sessions.startSession(applicationId, request()));
        assertEquals(code, refused.getErrorCode(), refused.getMessage());
    }

    private static List<String> ids(List<SessionSummary> summaries) {
        return summaries.stream().map(SessionSummary::getSessionId).toList();
    }

    private static StartSessionRequest request() {
        StartSessionRequest request = new StartSessionRequest();
        request.setClientToken(UUID.randomUUID().toString());
        request.setExecutionRoleArn(ROLE);
        return request;
    }

    // An application of type on releaseLabel; sessionEnabled is left out where it is null.
    // Catches: a session of an application with subnets taken for one in no VPC.
    @Test
    void aSessionsContainersAreInTheVpcOfTheSubnetsItsApplicationHadAsItStarted() {
        sessions.subnetVpcs = new NamedVpcs();
        CreateApplicationRequest create = applicationRequest("emr-7.13.0", "SPARK", true);
        String inNone = sessions.startSession(applications.createApplication(create).getApplicationId(), request())
                .getSessionId();
        CreateApplicationRequest inVpc = applicationRequest("emr-7.13.0", "SPARK", true);
        NetworkConfiguration network = new NetworkConfiguration();
        network.setSubnetIds(List.of("subnet-1"));
        network.setSecurityGroupIds(List.of("sg-1"));
        inVpc.setNetworkConfiguration(network);
        String placed = sessions.startSession(applications.createApplication(inVpc).getApplicationId(), request())
                .getSessionId();

        assertEquals(Optional.of(new Told(new VpcNetworkOwner(ACCOUNT_ID, REGION, "of subnet-1"),
                        WorkloadGroups.of(ACCOUNT_ID, List.of("sg-1")))),
                sessions.vpcOfContainer("c", resourceIdentityLabels("emr-serverless", placed, ACCOUNT_ID, REGION)));
        assertEquals(Optional.of(Told.NO_VPC),
                sessions.vpcOfContainer("c", resourceIdentityLabels("emr-serverless", inNone, ACCOUNT_ID, REGION)));
        assertEquals(Optional.empty(),
                sessions.vpcOfContainer("c", resourceIdentityLabels("emr", placed, ACCOUNT_ID, REGION)));
    }

    // Catches: a container that outlived its run's or session's record taken for one in no VPC, which is admitted
    // everywhere, or a job run's taken for one, as its labels are those of a session's.
    @Test
    void theVpcOfAContainerCannotBeToldOnlyWhenNeitherASessionNorAJobRunHasARecord() {
        jobRuns.subnetVpcs = new NamedVpcs();
        CreateApplicationRequest inVpc = applicationRequest("emr-7.13.0", "SPARK", null);
        NetworkConfiguration network = new NetworkConfiguration();
        network.setSubnetIds(List.of("subnet-1"));
        inVpc.setNetworkConfiguration(network);
        String placed = jobRun(applications.createApplication(inVpc).getApplicationId());
        String inNone = jobRun(application("emr-7.13.0", "SPARK", null));

        Map<String, Told> expected = Map.of(placed, new Told(new VpcNetworkOwner(ACCOUNT_ID, REGION, "of subnet-1")),
                inNone, Told.NO_VPC, "gone", Told.UNKNOWN);

        expected.forEach((id, told) -> assertEquals(Optional.of(told),
                sessions.vpcOfContainer("c", resourceIdentityLabels("emr-serverless", id, ACCOUNT_ID, REGION)), id));
        assertEquals(Optional.of(Told.UNKNOWN), sessions.vpcOfContainer("c",
                resourceIdentityLabels("emr-serverless", placed, "111111111111", REGION)));
    }

    private String jobRun(String applicationId) {
        JobDriver.SparkSubmit sparkSubmit = new JobDriver.SparkSubmit();
        sparkSubmit.setEntryPoint("s3://bucket/jobs/app.jar");
        JobDriver driver = new JobDriver();
        driver.setSparkSubmit(sparkSubmit);
        StartJobRunRequest request = new StartJobRunRequest();
        request.setClientToken(UUID.randomUUID().toString());
        request.setExecutionRoleArn(ROLE);
        request.setJobDriver(driver);
        return jobRuns.startJobRun(applicationId, request).getJobRunId();
    }

    private String application(String releaseLabel, String type, Boolean sessionEnabled) {
        return applications.createApplication(applicationRequest(releaseLabel, type, sessionEnabled))
                .getApplicationId();
    }

    private static CreateApplicationRequest applicationRequest(String releaseLabel, String type,
                                                               Boolean sessionEnabled) {
        CreateApplicationRequest create = new CreateApplicationRequest();
        create.setName("sessions");
        create.setReleaseLabel(releaseLabel);
        create.setType(type);
        create.setClientToken(UUID.randomUUID().toString());
        if (sessionEnabled != null) {
            InteractiveConfiguration interactive = new InteractiveConfiguration();
            interactive.setProperty("sessionEnabled", sessionEnabled);
            create.setInteractiveConfiguration(interactive);
        }
        return create;
    }
}
