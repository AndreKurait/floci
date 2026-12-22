package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaExecutorService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Answers;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.SdkField;
import software.amazon.awssdk.core.SdkPojo;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.AppConfigException;
import software.amazon.awssdk.services.appconfig.model.AppConfigResponse;
import software.amazon.awssdk.services.appconfig.model.ListApplicationsResponse;
import software.amazon.awssdk.services.appconfig.model.ListDeploymentStrategiesResponse;
import software.amazon.awssdk.services.appconfig.model.Validator;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * One owned hosted AppConfig application whose profile validates with a real Lambda function, created
 * through the SDK management routes, with only the Lambda executor scripted: each invocation is
 * captured with its event and answered with the outcome the case selects. Four hosted versions with
 * distinct content are stored. The cleanup removes every captured resource independently with a typed
 * absence check and restores the application collection.
 */
abstract class AppConfigLambdaValidatorFixture {
    static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    static final List<byte[]> CONTENTS = List.of(
            "{\"mode\":\"first\",\"message\":\"café\"}\n".getBytes(StandardCharsets.UTF_8),
            "{ \"mode\": \"second\", \"values\": [1, 2, 3] }".getBytes(StandardCharsets.UTF_8),
            "{\"mode\":\"third\",\"enabled\":false}".getBytes(StandardCharsets.UTF_8),
            "{\"mode\":\"fourth\",\"nested\":{\"value\":\"λ\"}}".getBytes(StandardCharsets.UTF_8));
    static final Set<String> EVENT_KEYS = Set.of(
            "applicationId", "configurationProfileId", "configurationVersion", "content", "uri");

    private final Duration callTimeout;
    private final Duration attemptTimeout;
    private final boolean withStrategy;
    AppConfigClient appConfig;
    LambdaClient lambda;
    IamClient iam;
    String application;
    String profile;
    String environment;
    String function;
    String functionArn;
    String role;
    String strategy;
    private List<Object> applicationsBefore;
    private List<Object> strategiesBefore;
    final List<Integer> versions = new ArrayList<>();
    final List<Captured> invocations = new CopyOnWriteArrayList<>();
    volatile String outcome;

    /**
     * Bounds every SDK call to {@code callTimeout} and each attempt to {@code attemptTimeout}, scripts
     * {@code initialOutcome} until a case selects another, and with {@code withStrategy} also owns an
     * all-at-once deployment strategy and restores the strategy collection.
     */
    AppConfigLambdaValidatorFixture(Duration callTimeout, Duration attemptTimeout, String initialOutcome,
                                    boolean withStrategy) {
        this.callTimeout = callTimeout;
        this.attemptTimeout = attemptTimeout;
        this.outcome = initialOutcome;
        this.withStrategy = withStrategy;
    }

    @BeforeEach
    void createOwnedHostedResourcesAndScriptOnlyTheExecutor() throws Exception {
        LambdaExecutorService executor = mock(LambdaExecutorService.class, call -> {
            if (!"invoke".equals(call.getMethod().getName())) {
                return Answers.RETURNS_DEFAULTS.answer(call);
            }
            LambdaFunction target = call.getArgument(0);
            byte[] payload = call.getArgument(1);
            InvocationType type = call.getArgument(2);
            invocations.add(new Captured(target.getFunctionArn(), type, JSON.readTree(payload)));
            String error = "throw".equals(outcome) ? "Unhandled" : null;
            String response = switch (outcome) {
                case "false" -> "false";
                case "object" -> "{\"statusCode\":500,\"error\":\"ordinary return value\"}";
                case "throw" -> "{\"errorType\":\"ValueError\",\"errorMessage\":\"configuration rejected\"}";
                default -> throw new IllegalStateException("No scripted outcome selected");
            };
            return new InvokeResult(200, error, response.getBytes(StandardCharsets.UTF_8), null, "scripted-invocation");
        });
        QuarkusMock.installMockForType(executor, LambdaExecutorService.class);
        appConfig = AwsTestClients.create(AppConfigClient.builder().overrideConfiguration(this::bound), "test",
                Region.US_EAST_1);
        lambda = AwsTestClients.create(LambdaClient.builder().overrideConfiguration(this::bound), "test", Region.US_EAST_1);
        iam = AwsTestClients.create(IamClient.builder().overrideConfiguration(this::bound), "test", Region.US_EAST_1);
        applicationsBefore = applications();
        if (withStrategy) {
            strategiesBefore = strategies();
        }
        String name = "validator-" + UUID.randomUUID();
        String roleName = name + "-role";
        String roleArn = iam.createRole(request -> request.roleName(roleName).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}
                """)).role().arn();
        role = roleName;
        byte[] zip = code();
        functionArn = lambda.createFunction(request -> request.functionName(name).runtime("python3.13")
                .handler("index.handler").role(roleArn).timeout(3)
                .code(value -> value.zipFile(SdkBytes.fromByteArray(zip)))).functionArn();
        function = name;
        lambda.addPermission(request -> request.functionName(function).statementId("appconfig-validation")
                .principal("appconfig.amazonaws.com").action("lambda:InvokeFunction"));
        application = appConfig.createApplication(request -> request.name(name)).id();
        environment = appConfig.createEnvironment(request -> request.applicationId(application).name(name)).id();
        profile = appConfig.createConfigurationProfile(request -> request.applicationId(application)
                .name(name).locationUri("hosted").type("AWS.Freeform")
                .validators(Validator.builder().type("LAMBDA").content(functionArn).build())).id();
        if (withStrategy) {
            strategy = appConfig.createDeploymentStrategy(request -> request.name(name)
                    .deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0).growthFactor(100.0f)
                    .growthType("LINEAR").replicateTo("NONE")).id();
        }
        for (byte[] content : CONTENTS) {
            versions.add(appConfig.createHostedConfigurationVersion(request -> request.applicationId(application)
                    .configurationProfileId(profile).contentType("application/json")
                    .content(SdkBytes.fromByteArray(content))).versionNumber());
        }
    }

    @AfterEach
    void removeEveryCapturedResourceAndRestoreTheApplicationCollection() {
        List<Executable> removals = new ArrayList<>();
        if (appConfig != null) {
            if (environment != null) {
                removals.add(() -> {
                    appConfig.deleteEnvironment(request -> request.applicationId(application)
                            .environmentId(environment).deletionProtectionCheck("BYPASS"));
                    absent(() -> appConfig.getEnvironment(request -> request.applicationId(application)
                            .environmentId(environment)));
                });
            }
            for (Integer version : versions) {
                removals.add(() -> {
                    appConfig.deleteHostedConfigurationVersion(request -> request.applicationId(application)
                            .configurationProfileId(profile).versionNumber(version));
                    absent(() -> appConfig.getHostedConfigurationVersion(request -> request.applicationId(application)
                            .configurationProfileId(profile).versionNumber(version)));
                });
            }
            if (profile != null) {
                removals.add(() -> {
                    assertTrue(appConfig.listHostedConfigurationVersions(request ->
                            request.applicationId(application).configurationProfileId(profile)).items().isEmpty());
                    appConfig.deleteConfigurationProfile(request -> request.applicationId(application)
                            .configurationProfileId(profile).deletionProtectionCheck("BYPASS"));
                    absent(() -> appConfig.getConfigurationProfile(request -> request.applicationId(application)
                            .configurationProfileId(profile)));
                });
            }
            if (application != null) {
                removals.add(() -> {
                    assertTrue(appConfig.listConfigurationProfiles(request ->
                            request.applicationId(application)).items().isEmpty());
                    assertTrue(appConfig.listEnvironments(request -> request.applicationId(application)).items().isEmpty());
                    appConfig.deleteApplication(request -> request.applicationId(application));
                    absent(() -> appConfig.getApplication(request -> request.applicationId(application)));
                });
            }
            if (strategy != null) {
                removals.add(() -> {
                    appConfig.deleteDeploymentStrategy(request -> request.deploymentStrategyId(strategy));
                    absent(() -> appConfig.getDeploymentStrategy(request -> request.deploymentStrategyId(strategy)));
                });
            }
            if (strategiesBefore != null) {
                removals.add(() -> assertEquals(strategiesBefore, strategies()));
            }
            if (applicationsBefore != null) {
                removals.add(() -> assertEquals(applicationsBefore, applications()));
            }
        }
        if (function != null) {
            removals.add(() -> {
                lambda.deleteFunction(request -> request.functionName(function));
                ResourceNotFoundException error = assertThrows(ResourceNotFoundException.class,
                        () -> lambda.getFunction(request -> request.functionName(function)));
                assertEquals(404, error.statusCode());
            });
        }
        if (role != null) {
            removals.add(() -> {
                iam.deleteRole(request -> request.roleName(role));
                NoSuchEntityException error = assertThrows(NoSuchEntityException.class,
                        () -> iam.getRole(request -> request.roleName(role)));
                assertEquals(404, error.statusCode());
            });
        }
        try {
            assertAll("Remove independent captured resources", removals);
        } finally {
            if (appConfig != null) {
                appConfig.close();
            }
            if (lambda != null) {
                lambda.close();
            }
            if (iam != null) {
                iam.close();
            }
        }
    }

    List<Object> applications() {
        List<Object> result = new ArrayList<>();
        String next = null;
        for (int page = 0; page < 100; page++) {
            String token = next;
            ListApplicationsResponse response = appConfig.listApplications(request ->
                    request.maxResults(50).nextToken(token));
            response.items().forEach(applicationItem -> result.add(fields(applicationItem)));
            next = response.nextToken();
            if (next == null) {
                break;
            }
        }
        assertNull(next, "Bounded collection exhausted");
        result.sort(Comparator.comparing(Object::toString));
        return result;
    }

    List<Object> strategies() {
        List<Object> result = new ArrayList<>();
        String next = null;
        for (int page = 0; page < 100; page++) {
            String token = next;
            ListDeploymentStrategiesResponse response = appConfig.listDeploymentStrategies(request ->
                    request.maxResults(50).nextToken(token));
            response.items().forEach(applicationItem -> result.add(fields(applicationItem)));
            next = response.nextToken();
            if (next == null) {
                break;
            }
        }
        assertNull(next, "Bounded collection exhausted");
        result.sort(Comparator.comparing(Object::toString));
        return result;
    }

    static Object fields(Object value) {
        if (value instanceof SdkBytes bytes) {
            return Base64.getEncoder().encodeToString(bytes.asByteArray());
        }
        if (value instanceof SdkPojo pojo) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (SdkField<?> field : pojo.sdkFields()) {
                result.put(field.memberName(), fields(field.getValueOrDefault(pojo)));
            }
            return result;
        }
        if (value instanceof List<?> values) {
            return values.stream().map(AppConfigLambdaValidatorFixture::fields).toList();
        }
        if (value instanceof Map<?, ?> values) {
            Map<Object, Object> result = new LinkedHashMap<>();
            values.forEach((key, item) -> result.put(key, fields(item)));
            return result;
        }
        return value;
    }

    static Verdict verdict(Supplier<? extends AppConfigResponse> operation) {
        try {
            return new Verdict(operation.get().sdkHttpResponse().statusCode(), null);
        } catch (AppConfigException error) {
            return new Verdict(error.statusCode(), error.awsErrorDetails().errorCode());
        }
    }

    static void absent(Supplier<? extends AppConfigResponse> operation) {
        assertEquals(new Verdict(404, "ResourceNotFoundException"), verdict(operation));
    }

    static byte[] code() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.py"));
            zip.write("def handler(event, context):\n    return None\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private void bound(ClientOverrideConfiguration.Builder config) {
        config.apiCallTimeout(callTimeout).apiCallAttemptTimeout(attemptTimeout).retryPolicy(RetryPolicy.none());
    }

    record Captured(String functionArn, InvocationType type, JsonNode event) {}

    record Verdict(int status, String code) {}
}
