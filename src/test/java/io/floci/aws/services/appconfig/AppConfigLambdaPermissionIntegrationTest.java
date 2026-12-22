package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.appconfig.model.ListConfigurationProfilesResponse;
import software.amazon.awssdk.services.appconfig.model.ListDeploymentsResponse;
import software.amazon.awssdk.services.appconfig.model.ListEnvironmentsResponse;
import software.amazon.awssdk.services.appconfig.model.ListHostedConfigurationVersionsResponse;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Signed SDK resource-policy admission and deployment-state controls. Only the Lambda executor
 * is scripted; permission evaluation, AppConfig routes and stored state use the actual services.
 * Real handler execution and the live Validate-only timing oracle are qualified separately.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AppConfigLambdaPermissionIntegrationTest extends AppConfigLambdaValidatorFixture {
    AppConfigLambdaPermissionIntegrationTest() {
        super(Duration.ofSeconds(25), Duration.ofSeconds(20), "false", true);
    }

    @ParameterizedTest
    @CsvSource({"missing,false", "account,true", "wrong-account,false", "profile,true",
            "application,false", "subtree,true", "wildcard,true", "removed,false"})
    void resourcePermissionControlsValidateAndStartWithoutChangingRefusedState(String permission, boolean allowed) {
        assertEquals(new Verdict(201, null), start(versions.getFirst()));
        configurePermission(permission);
        List<Executable> checks = new ArrayList<>();
        int version = versions.get(1);
        for (String operation : List.of("validate", "deploy")) {
            Map<String, Object> before = snapshot();
            int priorCalls = invocations.size();
            Verdict result = "validate".equals(operation)
                    ? verdict(() -> appConfig.validateConfiguration(request -> request.applicationId(function)
                            .configurationProfileId(function).configurationVersion(Integer.toString(version))))
                    : start(version);
            Map<String, Object> after = snapshot();
            List<Captured> observed = List.copyOf(invocations.subList(priorCalls, invocations.size()));
            checks.add(() -> assertEquals(allowed
                    ? new Verdict("validate".equals(operation) ? 204 : 201, null)
                    : new Verdict(400, "BadRequestException"), result));
            if (!allowed || "validate".equals(operation)) {
                checks.add(() -> assertEquals(before, after, "The complete AppConfig state is preserved"));
            } else {
                checks.add(() -> assertDeploymentDelta(before, after, version, 2));
            }
            checks.add(() -> {
                assertEquals(allowed ? 1 : 0, observed.size(), "Permission is evaluated before executor dispatch");
                if (allowed) {
                    assertEvent(observed.getFirst(), version, CONTENTS.get(1));
                }
            });
        }
        assertAll("Both entry points use the configured resource permission", checks);
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "object", "throw"})
    void deploymentUsesFunctionErrorAndRetainsEveryPreviousRecord(String behavior) {
        assertEquals(new Verdict(201, null), start(versions.getFirst()));
        outcome = behavior;
        List<Executable> checks = new ArrayList<>();
        for (int index = 1; index < versions.size(); index++) {
            int version = versions.get(index);
            int expectedNumber = index + 1;
            byte[] content = CONTENTS.get(index);
            Map<String, Object> before = snapshot();
            int priorCalls = invocations.size();
            Verdict result = start(version);
            Map<String, Object> after = snapshot();
            List<Captured> observed = List.copyOf(invocations.subList(priorCalls, invocations.size()));
            checks.add(() -> assertEquals("throw".equals(behavior)
                    ? new Verdict(400, "BadRequestException") : new Verdict(201, null), result));
            if ("throw".equals(behavior)) {
                checks.add(() -> assertEquals(before, after, "Refusal preserves every deployment and active byte"));
            } else {
                checks.add(() -> assertDeploymentDelta(before, after, version, expectedNumber));
            }
            checks.add(() -> {
                assertEquals(1, observed.size());
                assertEvent(observed.getFirst(), version, content);
            });
        }
        assertAll("Every deployment outcome and complete stored state", checks);
    }

    private void configurePermission(String variant) {
        lambda.removePermission(request -> request.functionName(function).statementId("appconfig-validation"));
        if ("missing".equals(variant)) {
            return;
        }
        AwsArnUtils.Arn target = AwsArnUtils.parse(functionArn);
        String root = new AwsArnUtils.Arn(target.partition(), "appconfig", target.region(), target.accountId(),
                "application/" + application).toString();
        String sourceArn = switch (variant) {
            case "profile" -> root + "/configurationprofile/" + profile;
            case "application" -> root;
            case "subtree" -> root + "/*";
            case "wildcard" -> new AwsArnUtils.Arn(target.partition(), "appconfig", target.region(),
                    target.accountId(), "*").toString();
            default -> null;
        };
        String account = "wrong-account".equals(variant) ? "999999999999" : target.accountId();
        lambda.addPermission(request -> request.functionName(function).statementId("appconfig-validation")
                .principal("appconfig.amazonaws.com").action("lambda:InvokeFunction")
                .sourceAccount(account).sourceArn(sourceArn));
        if ("removed".equals(variant)) {
            Map<String, Object> before = snapshot();
            assertEquals(new Verdict(204, null), verdict(() -> appConfig.validateConfiguration(request ->
                    request.applicationId(application).configurationProfileId(profile)
                            .configurationVersion(Integer.toString(versions.getFirst())))));
            assertEquals(before, snapshot());
            lambda.removePermission(request -> request.functionName(function).statementId("appconfig-validation"));
        }
    }

    private Verdict start(int version) {
        return verdict(() -> appConfig.startDeployment(request -> request.applicationId(function)
                .environmentId(function).configurationProfileId(function)
                .configurationVersion(Integer.toString(version)).deploymentStrategyId(strategy)));
    }

    private void assertEvent(Captured invocation, int version, byte[] content) {
        assertEquals(functionArn, invocation.functionArn());
        assertEquals(InvocationType.RequestResponse, invocation.type());
        JsonNode event = invocation.event();
        assertNotNull(event);
        assertTrue(event.isObject());
        assertEquals(EVENT_KEYS, event.properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet()));
        event.properties().forEach(entry -> assertTrue(entry.getValue().isString(), entry.getKey()));
        assertEquals(JSON.valueToTree(Map.of(
                "applicationId", application, "configurationProfileId", profile,
                "configurationVersion", Integer.toString(version),
                "content", Base64.getEncoder().encodeToString(content), "uri", "hosted")), event);
    }

    private void assertDeploymentDelta(Map<String, Object> before, Map<String, Object> after,
                                       int version, int number) {
        for (String key : before.keySet()) {
            if (!Set.of("deployments", "deploymentDetails", "active").contains(key)) {
                assertEquals(before.get(key), after.get(key), key);
            }
        }
        Map<?, ?> beforePage = (Map<?, ?>) before.get("deployments");
        Map<?, ?> afterPage = (Map<?, ?>) after.get("deployments");
        List<?> beforeItems = (List<?>) beforePage.get("Items");
        List<?> afterItems = (List<?>) afterPage.get("Items");
        assertEquals(beforePage.keySet(), afterPage.keySet());
        for (Object key : beforePage.keySet()) {
            if (!"Items".equals(key)) {
                assertEquals(beforePage.get(key), afterPage.get(key));
            }
        }
        assertEquals(beforeItems.size() + 1, afterItems.size());
        assertEquals(beforeItems, afterItems.stream()
                .filter(item -> !Integer.valueOf(number).equals(((Map<?, ?>) item).get("DeploymentNumber"))).toList());
        List<?> beforeDetails = (List<?>) before.get("deploymentDetails");
        List<?> afterDetails = (List<?>) after.get("deploymentDetails");
        assertEquals(beforeDetails.size() + 1, afterDetails.size());
        assertEquals(beforeDetails, afterDetails.stream()
                .filter(item -> !Integer.valueOf(number).equals(((Map<?, ?>) item).get("DeploymentNumber"))).toList());
        Map<?, ?> added = (Map<?, ?>) afterDetails.stream()
                .filter(item -> Integer.valueOf(number).equals(((Map<?, ?>) item).get("DeploymentNumber")))
                .findFirst().orElseThrow();
        assertEquals(Integer.toString(version), added.get("ConfigurationVersion"));
        assertEquals("COMPLETE", added.get("State"));
        Map<?, ?> active = (Map<?, ?>) after.get("active");
        assertEquals(Integer.toString(version), active.get("ConfigurationVersion"));
        assertEquals(Base64.getEncoder().encodeToString(CONTENTS.get(versions.indexOf(version))), active.get("Content"));
        assertEquals("application/json", active.get("ContentType"));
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
                () -> assertEquals(versions.size(), listedVersions.items().size()));
        List<Object> hosted = new ArrayList<>();
        for (Integer version : versions) {
            hosted.add(fields(appConfig.getHostedConfigurationVersion(request -> request.applicationId(application)
                    .configurationProfileId(profile).versionNumber(version))));
        }
        Map<String, Object> state = new LinkedHashMap<>(Map.of(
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
                "deployments", fields(deployments)));
        state.put("strategies", strategies());
        state.put("deploymentDetails", deployments.items().stream().map(item -> fields(appConfig.getDeployment(request ->
                request.applicationId(application).environmentId(environment)
                        .deploymentNumber(item.deploymentNumber())))).toList());
        state.put("active", fields(appConfig.getConfiguration(request -> request.application(application)
                .environment(environment).configuration(profile).clientId(function))));
        return state;
    }

}
