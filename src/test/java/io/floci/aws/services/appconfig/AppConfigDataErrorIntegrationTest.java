package io.floci.aws.services.appconfig;

import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfigdata.AppConfigDataClient;
import software.amazon.awssdk.services.appconfigdata.model.BadRequestException;
import software.amazon.awssdk.services.appconfigdata.model.BadRequestReason;
import software.amazon.awssdk.services.appconfigdata.model.GetLatestConfigurationResponse;
import software.amazon.awssdk.services.appconfigdata.model.InvalidParameterProblem;
import software.amazon.awssdk.services.appconfigdata.model.ResourceNotFoundException;
import software.amazon.awssdk.services.appconfigdata.model.ResourceType;
import software.amazon.awssdk.services.appconfigdata.model.StartConfigurationSessionRequest;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class AppConfigDataErrorIntegrationTest {
    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final AppConfigClient control = account.client(AppConfigClient.builder());
    private final AppConfigDataClient data = account.client(AppConfigDataClient.builder());

    @ParameterizedTest
    @EnumSource(value = ResourceType.class, names = {"APPLICATION", "ENVIRONMENT", "CONFIGURATION_PROFILE"})
    void missingResourcesKeepTheirSdkTypeAndRequestReference(ResourceType type) {
        Resources resources = create();
        String missing = "missing-" + UUID.randomUUID();
        StartConfigurationSessionRequest.Builder request = resources.request().toBuilder();
        switch (type) {
            case APPLICATION -> request.applicationIdentifier(missing);
            case ENVIRONMENT -> request.environmentIdentifier(missing);
            case CONFIGURATION_PROFILE -> request.configurationProfileIdentifier(missing);
            default -> throw new AssertionError(type);
        }
        ResourceNotFoundException error = assertThrows(ResourceNotFoundException.class,
                () -> data.startConfigurationSession(request.build()));
        assertMissing(error, type, missing);
        String token = data.startConfigurationSession(resources.request()).initialConfigurationToken();
        assertEquals(0, data.getLatestConfiguration(requestBuilder ->
                requestBuilder.configurationToken(token)).configuration().asByteArray().length);
    }

    @ParameterizedTest
    @EnumSource(value = ResourceType.class, names = {"APPLICATION", "ENVIRONMENT"})
    void deletedSessionResourcesIdentifyTheConfigurationWithoutConsumingTheToken(ResourceType type) {
        Resources resources = create();
        String token = data.startConfigurationSession(resources.request()).initialConfigurationToken();
        control.deleteEnvironment(request -> request.applicationId(resources.application())
                .environmentId(resources.environment()).deletionProtectionCheck("BYPASS"));
        if (type == ResourceType.APPLICATION) {
            control.deleteConfigurationProfile(request -> request.applicationId(resources.application())
                    .configurationProfileId(resources.profile()).deletionProtectionCheck("BYPASS"));
            control.deleteApplication(request -> request.applicationId(resources.application()));
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            ResourceNotFoundException error = assertThrows(ResourceNotFoundException.class,
                    () -> data.getLatestConfiguration(request -> request.configurationToken(token)));
            assertMissing(error, ResourceType.CONFIGURATION, token);
        }
        ResourceNotFoundException error = assertThrows(ResourceNotFoundException.class,
                () -> data.startConfigurationSession(resources.request()));
        assertMissing(error, type, type == ResourceType.APPLICATION
                ? resources.application() : resources.environment());
    }

    /**
     * The token a poll of a session requiring a poll interval hands back, polled at once, is refused in the shape the
     * SDK models: BadRequestException with Reason InvalidParameters and the token's Problem PollIntervalNotSatisfied.
     */
    @Test
    void anEarlyPollOfASessionRequiringAPollIntervalIsRefusedAsTheSdkModelsIt() {
        Resources resources = create();
        String token = data.startConfigurationSession(resources.request().toBuilder()
                .requiredMinimumPollIntervalInSeconds(60).build()).initialConfigurationToken();
        GetLatestConfigurationResponse first = data.getLatestConfiguration(request ->
                request.configurationToken(token));
        assertEquals(60, first.nextPollIntervalInSeconds());

        BadRequestException early = assertThrows(BadRequestException.class, () -> data.getLatestConfiguration(
                request -> request.configurationToken(first.nextPollConfigurationToken())));

        assertEquals(400, early.statusCode());
        assertEquals("Request too early", early.awsErrorDetails().errorMessage());
        assertEquals(BadRequestReason.INVALID_PARAMETERS, early.reason());
        assertEquals(InvalidParameterProblem.POLL_INTERVAL_NOT_SATISFIED,
                early.details().invalidParameters().get("ConfigurationToken").problem());
    }

    private static void assertMissing(ResourceNotFoundException error, ResourceType type, String identifier) {
        assertEquals(404, error.statusCode());
        assertEquals(type, error.resourceType());
        String parameter = switch (type) {
            case APPLICATION -> "ApplicationIdentifier";
            case ENVIRONMENT -> "EnvironmentIdentifier";
            case CONFIGURATION_PROFILE -> "ConfigurationProfileIdentifier";
            case CONFIGURATION -> "ConfigurationToken";
            default -> throw new AssertionError(type);
        };
        assertEquals(Map.of(parameter, identifier), error.referencedBy());
    }

    private Resources create() {
        String application = control.createApplication(request -> request.name("errors")).id();
        String environment = control.createEnvironment(request -> request.applicationId(application).name("test")).id();
        String profile = control.createConfigurationProfile(request -> request.applicationId(application)
                .name("settings").locationUri("hosted")).id();
        return new Resources(application, environment, profile);
    }

    private record Resources(String application, String environment, String profile) {
        StartConfigurationSessionRequest request() {
            return StartConfigurationSessionRequest.builder().applicationIdentifier(application)
                    .environmentIdentifier(environment).configurationProfileIdentifier(profile).build();
        }
    }
}
