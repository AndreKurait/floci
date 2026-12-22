package io.floci.aws.services.appconfig;

import io.floci.aws.services.lambda.model.InvocationType;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.appconfig.model.ListConfigurationProfilesResponse;
import software.amazon.awssdk.services.appconfig.model.ListDeploymentsResponse;
import software.amazon.awssdk.services.appconfig.model.ListEnvironmentsResponse;
import software.amazon.awssdk.services.appconfig.model.ListHostedConfigurationVersionsResponse;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real SDK AppConfig and Lambda management routes with a scripted Lambda executor. These cases
 * qualify event construction, function outcome handling and stored AppConfig preservation.
 * They do not execute a Lambda runtime or establish permission-failure or deadline behavior.
 */
@QuarkusTest
class AppConfigLambdaValidatorIntegrationTest extends AppConfigLambdaValidatorFixture {
    AppConfigLambdaValidatorIntegrationTest() {
        super(Duration.ofSeconds(10), Duration.ofSeconds(5), null, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "object", "throw"})
    void hostedValidationUsesTheExactEventAndFunctionErrorWithoutChangingStoredConfiguration(String behavior) {
        outcome = behavior;
        List<Executable> checks = new ArrayList<>();
        for (int index = 0; index < versions.size(); index++) {
            int version = versions.get(index);
            String expectedContent = Base64.getEncoder().encodeToString(CONTENTS.get(index));
            Map<String, Object> before = snapshot();
            int priorCalls = invocations.size();
            Verdict result = verdict(() -> appConfig.validateConfiguration(request -> request.applicationId(application)
                    .configurationProfileId(profile).configurationVersion(Integer.toString(version))));
            Map<String, Object> after = snapshot();
            List<Captured> observed = List.copyOf(invocations.subList(priorCalls, invocations.size()));
            checks.add(() -> assertEquals(before, after, "Every selected AppConfig field remains unchanged"));
            checks.add(() -> assertEquals("throw".equals(behavior)
                    ? new Verdict(400, "BadRequestException") : new Verdict(204, null), result));
            checks.add(() -> {
                assertEquals(1, observed.size(), "One synchronous Lambda invocation for this hosted version");
                Captured invocation = observed.getFirst();
                assertEquals(functionArn, invocation.functionArn());
                assertEquals(InvocationType.RequestResponse, invocation.type());
                JsonNode event = invocation.event();
                assertNotNull(event);
                assertTrue(event.isObject());
                assertEquals(EVENT_KEYS, event.properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet()));
                event.properties().forEach(entry -> assertTrue(entry.getValue().isString(), entry.getKey()));
                assertEquals(JSON.valueToTree(Map.of(
                        "applicationId", application, "configurationProfileId", profile,
                        "configurationVersion", Integer.toString(version), "content", expectedContent,
                        "uri", "hosted")), event);
            });
        }
        assertAll("Every version, verdict and complete stored state", checks);
    }

    private Map<String, Object> snapshot() {
        ListConfigurationProfilesResponse profiles = appConfig.listConfigurationProfiles(request ->
                request.applicationId(application));
        ListEnvironmentsResponse environments = appConfig.listEnvironments(request -> request.applicationId(application));
        ListHostedConfigurationVersionsResponse listedVersions = appConfig.listHostedConfigurationVersions(request ->
                request.applicationId(application).configurationProfileId(profile));
        ListDeploymentsResponse deployments = appConfig.listDeployments(request -> request.applicationId(application)
                .environmentId(environment));
        assertAll(() -> assertNull(profiles.nextToken()), () -> assertNull(environments.nextToken()),
                () -> assertNull(listedVersions.nextToken()), () -> assertNull(deployments.nextToken()),
                () -> assertEquals(1, profiles.items().size()), () -> assertEquals(1, environments.items().size()),
                () -> assertEquals(versions.size(), listedVersions.items().size()),
                () -> assertTrue(deployments.items().isEmpty()));
        List<Object> hosted = new ArrayList<>();
        for (Integer version : versions) {
            hosted.add(fields(appConfig.getHostedConfigurationVersion(request -> request.applicationId(application)
                    .configurationProfileId(profile).versionNumber(version))));
        }
        return Map.of(
                "applications", applications(),
                "application", fields(appConfig.getApplication(request -> request.applicationId(application))),
                "profile", fields(appConfig.getConfigurationProfile(request -> request.applicationId(application)
                        .configurationProfileId(profile))),
                "profiles", fields(profiles),
                "environment", fields(appConfig.getEnvironment(request -> request.applicationId(application)
                        .environmentId(environment))),
                "environments", fields(environments),
                "versions", fields(listedVersions),
                "contents", hosted,
                "deployments", fields(deployments));
    }

}
