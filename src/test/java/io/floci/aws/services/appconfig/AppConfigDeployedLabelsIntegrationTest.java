package io.floci.aws.services.appconfig;

import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.common.annotation.Identifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.services.appconfig.model.DeploymentSummary;
import software.amazon.awssdk.services.appconfig.model.GetDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.ResourceNotFoundException;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.appconfigdata.model.GetLatestConfigurationResponse;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
@Timeout(90)
class AppConfigDeployedLabelsIntegrationTest extends AppConfigOwnedApplicationFixture {
    AppConfigDeployedLabelsIntegrationTest() {
        super("deployed-label-", "audit.appconfig.deployed-labels.directory",
                "target/deployed-labels-wire", false);
    }

    @BeforeEach
    void openOwnedClients() {
        openClientsIn(Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L)));
    }

    @Test
    void numericValidationRemainsAWorkingControl() {
        configureSchema(false);
        assertEquals(204, client.validateConfiguration(request -> request.applicationId(application)
                .configurationProfileId(profile).configurationVersion("1")).sdkHttpResponse().statusCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactLabelValidationUsesTheSelectedHostedVersion(boolean schema) {
        configureSchema(schema);
        Map<String, AwsResponse> before = snapshot();
        Outcome outcome = attempt(() -> client.validateConfiguration(request -> request.applicationId(application)
                .configurationProfileId(profile).configurationVersion("release-a")));
        Map<String, AwsResponse> after = snapshot();
        assertAll(() -> assertEquals(new Outcome(204, null), outcome), () -> assertEquals(before, after));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Release-A", "missing-label"})
    void unknownValidationLabelRefusesWithoutChangingCompleteModeledState(String selector) {
        configureSchema(false);
        Map<String, AwsResponse> before = snapshot();
        Outcome outcome = attempt(() -> client.validateConfiguration(request -> request.applicationId(application)
                .configurationProfileId(profile).configurationVersion(selector)));
        Map<String, AwsResponse> after = snapshot();
        assertAll(() -> assertEquals(new Outcome(404, "ResourceNotFoundException"), outcome),
                () -> assertEquals(before, after));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void labelDeploymentReturnsCanonicalNumberAndLabelInStartGetAndList(boolean schema) throws IOException {
        configureSchema(schema);
        StartDeploymentResponse started = start("release-a");
        JsonNode raw = wire.lastResponse("StartDeployment");
        GetDeploymentResponse fetched = client.getDeployment(request -> request.applicationId(application)
                .environmentId(environment).deploymentNumber(started.deploymentNumber()));
        List<DeploymentSummary> listed = deployments(environment);
        assertEquals(1, listed.size());
        DeploymentSummary summary = listed.getFirst();
        assertAll(() -> assertEquals(201, started.sdkHttpResponse().statusCode()),
                () -> assertEquals(1, started.deploymentNumber()),
                () -> assertEquals("1", started.configurationVersion()),
                () -> assertEquals("release-a", started.versionLabel()),
                () -> assertEquals("1", fetched.configurationVersion()),
                () -> assertEquals("release-a", fetched.versionLabel()),
                () -> assertEquals("1", summary.configurationVersion()),
                () -> assertEquals("release-a", summary.versionLabel()),
                () -> assertEquals("1", raw.path("ConfigurationVersion").asString()),
                () -> assertEquals("release-a", raw.path("VersionLabel").asString()));
        GetLatestConfigurationResponse content = poll(newSession());
        assertArrayEquals(LABELED, content.configuration().asByteArray());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Release-A", "missing-label"})
    void unknownDeploymentLabelRefusesWithoutChangingStateOrConsumingANumber(String selector) {
        configureSchema(false);
        StartDeploymentResponse first = start("1");
        Map<String, AwsResponse> before = snapshot();
        Outcome outcome = attempt(() -> start(selector));
        Map<String, AwsResponse> after = snapshot();
        StartDeploymentResponse next = start("2");
        assertAll(() -> assertEquals(1, first.deploymentNumber()),
                () -> assertEquals(new Outcome(404, "ResourceNotFoundException"), outcome),
                () -> assertEquals(before, after),
                () -> assertEquals(2, next.deploymentNumber()));
    }

    @Test
    void numericDeploymentOfLabeledContentExposesTheHostedLabelOnNewContent() {
        configureSchema(false);
        StartDeploymentResponse started = start("1");
        String token = newSession();
        GetLatestConfigurationResponse response = poll(token);
        assertAll(() -> assertEquals("1", started.configurationVersion()),
                () -> assertEquals("release-a", started.versionLabel()),
                () -> assertArrayEquals(LABELED, response.configuration().asByteArray()),
                () -> assertEquals("application/json", response.contentType()),
                () -> assertEquals("release-a", response.versionLabel()),
                () -> assertEquals(Optional.of("release-a"),
                        response.sdkHttpResponse().firstMatchingHeader("Version-Label")),
                () -> assertEquals(15, response.nextPollIntervalInSeconds()),
                () -> assertNotEquals(token, response.nextPollConfigurationToken()));
    }

    @Test
    void unchangedContentOmitsLabelHeaderAndRetainsContentType() {
        // The data plane times the session's poll interval by this clock, which is passed on instead of waited out.
        AtomicReference<Duration> ahead = new AtomicReference<>(Duration.ZERO);
        QuarkusMock.installMockForType(new AheadClock(ahead), Clock.class, Identifier.Literal.of("appconfigdata"));
        configureSchema(false);
        start("1");
        GetLatestConfigurationResponse first = poll(newSession());
        assertEquals(15, first.nextPollIntervalInSeconds());
        ahead.set(Duration.ofSeconds(first.nextPollIntervalInSeconds()).plusMillis(200));
        GetLatestConfigurationResponse unchanged = poll(first.nextPollConfigurationToken());
        assertAll(() -> assertArrayEquals(LABELED, first.configuration().asByteArray()),
                () -> assertArrayEquals(new byte[0], unchanged.configuration().asByteArray()),
                () -> assertEquals("application/json", unchanged.contentType()),
                () -> assertNull(unchanged.versionLabel()),
                () -> assertEquals(Optional.empty(), unchanged.sdkHttpResponse().firstMatchingHeader("Version-Label")),
                () -> assertEquals(15, unchanged.nextPollIntervalInSeconds()),
                () -> assertNotEquals(first.nextPollConfigurationToken(), unchanged.nextPollConfigurationToken()));
    }

    @Test
    void numericUnlabeledDeploymentOmitsLabelInDeploymentAndDataResponses() throws IOException {
        configureSchema(false);
        StartDeploymentResponse started = start("2");
        JsonNode raw = wire.lastResponse("StartDeployment");
        GetLatestConfigurationResponse response = poll(newSession());
        assertAll(() -> assertEquals("2", started.configurationVersion()),
                () -> assertNull(started.versionLabel()),
                () -> assertFalse(raw.has("VersionLabel")),
                () -> assertArrayEquals(UNLABELED, response.configuration().asByteArray()),
                () -> assertEquals("application/json", response.contentType()),
                () -> assertNull(response.versionLabel()),
                () -> assertEquals(Optional.empty(), response.sdkHttpResponse().firstMatchingHeader("Version-Label")));
    }

    /** The system clock, {@code ahead} of it. */
    private static final class AheadClock extends Clock {
        private final AtomicReference<Duration> ahead;

        AheadClock(AtomicReference<Duration> ahead) {
            this.ahead = ahead;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.now().plus(ahead.get());
        }
    }
}
