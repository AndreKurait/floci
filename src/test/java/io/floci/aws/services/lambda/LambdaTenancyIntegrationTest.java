package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EchoedTenants;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionRequest;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.lambda.model.FunctionUrlAuthType;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.SnapStartApplyOn;
import software.amazon.awssdk.services.lambda.model.TenantIsolationMode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A function with tenant isolation, whose invocations name their tenant and never run in another tenant's environment
 * (https://docs.aws.amazon.com/lambda/latest/dg/tenant-isolation.html).
 */
@QuarkusTest
class LambdaTenancyIntegrationTest {

    private static final String NAMES_NO_TENANT = "The invoked function is enabled with tenancy configuration. "
            + "Add a valid tenant ID in your request and try again.";

    @InjectMock
    LambdaRuntimeLauncher launcher;

    private final List<String> functions = new ArrayList<>();
    private List<String> served;
    private LambdaClient lambda;

    @BeforeEach
    void setUp() {
        served = EchoedTenants.startWith(launcher);
        when(launcher.supportsProvisionedConcurrency()).thenReturn(true);
        lambda = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteFunctions() {
        functions.forEach(name -> lambda.deleteFunction(request -> request.functionName(name)));
        lambda.close();
    }

    private String create(Consumer<CreateFunctionRequest.Builder> settings) {
        String name = "tenants-" + UUID.randomUUID().toString().substring(0, 8);
        lambda.createFunction(request -> settings.accept(request.functionName(name).runtime("nodejs22.x")
                .handler("index.handler").role("arn:aws:iam::000000000000:role/r")
                .code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 1;"))))));
        functions.add(name);
        return name;
    }

    private String createIsolated() {
        return create(request -> request.publish(true)
                .tenancyConfig(tenancy -> tenancy.tenantIsolationMode(TenantIsolationMode.PER_TENANT)));
    }

    private JsonPath invoke(String name, String tenantId) {
        return JsonPath.from(lambda.invoke(request -> request.functionName(name).tenantId(tenantId))
                .payload().asUtf8String());
    }

    @Test
    void theFunctionAndItsVersionsReportTheirIsolationMode() {
        String name = createIsolated();

        FunctionConfiguration latest = lambda.getFunction(request -> request.functionName(name)).configuration();
        assertEquals(TenantIsolationMode.PER_TENANT, latest.tenancyConfig().tenantIsolationMode());
        assertEquals(TenantIsolationMode.PER_TENANT, lambda.getFunctionConfiguration(
                request -> request.functionName(name).qualifier("1")).tenancyConfig().tenantIsolationMode());
        assertNull(lambda.getFunctionConfiguration(request -> request.functionName(create(function -> { })))
                .tenancyConfig());
    }

    @Test
    void anEnvironmentServesTheOneTenantItWasStartedFor() {
        String name = createIsolated();

        JsonPath acme = invoke(name, "acme");
        JsonPath globex = invoke(name, "globex");
        JsonPath acmeAgain = invoke(name, "acme");

        assertEquals("acme", acme.getString("tenant"));
        assertEquals("globex", globex.getString("tenant"));
        assertNotEquals(acme.getString("environment"), globex.getString("environment"));
        assertEquals("acme", acmeAgain.getString("tenant"));
        assertEquals(acme.getString("environment"), acmeAgain.getString("environment"));
    }

    @ParameterizedTest
    @EnumSource(value = InvocationType.class, names = {"REQUEST_RESPONSE", "EVENT"})
    void anInvocationThatNamesNoTenantIsRefused(InvocationType type) {
        String name = createIsolated();

        InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                () -> lambda.invoke(request -> request.functionName(name).invocationType(type)));

        assertEquals(NAMES_NO_TENANT, refused.awsErrorDetails().errorMessage());
        verify(launcher, never()).launch(any());
    }

    @Test
    void anInvocationOfAnyOtherFunctionThatNamesATenantIsRefused() {
        String name = create(request -> { });

        assertThrows(InvalidParameterValueException.class, () -> invoke(name, "acme"));

        verify(launcher, never()).launch(any());
    }

    @Test
    void anEventRunsForItsTenant() {
        String name = createIsolated();

        assertEquals(202, lambda.invoke(request -> request.functionName(name).tenantId("acme")
                .invocationType(InvocationType.EVENT)).statusCode());

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(List.of("acme"), served));
    }

    @Test
    void aStreamedInvocationNamesItsTenantToo() {
        String name = createIsolated();

        stream(name, null).then().statusCode(400)
                .header("x-amzn-ErrorType", containsString("InvalidParameterValueException"))
                .body("message", equalTo(NAMES_NO_TENANT));
        String events = stream(name, "acme").then().statusCode(200).extract().asString();

        assertTrue(events.contains("\"tenant\":\"acme\""), events);
    }

    private static Response stream(String name, String tenantId) {
        return tenantId == null
                ? given().body("{}").post("/2021-11-15/functions/" + name + "/response-streaming-invocations")
                : given().header(LambdaTenancy.TENANT_HEADER, tenantId).body("{}")
                        .post("/2021-11-15/functions/" + name + "/response-streaming-invocations");
    }

    @ParameterizedTest
    @ValueSource(strings = {"acme#1", "acme,globex"})
    void aTenantIdWithAnotherCharacterIsRefused(String tenantId) {
        String name = createIsolated();

        LambdaException refused = assertThrows(LambdaException.class, () -> invoke(name, tenantId));

        assertEquals(400, refused.statusCode());
        assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
    }

    @Test
    void aTenantIdLongerThanTheLimitIsRefused() {
        String name = createIsolated();

        assertEquals("a".repeat(256), invoke(name, "a".repeat(256)).getString("tenant"));
        assertEquals("ValidationException", assertThrows(LambdaException.class, () -> invoke(name, "a".repeat(257)))
                .awsErrorDetails().errorCode());
    }

    @Test
    void anotherIsolationModeIsRefused() {
        LambdaException refused = assertThrows(LambdaException.class, () -> create(
                request -> request.tenancyConfig(tenancy -> tenancy.tenantIsolationMode("PER_CALL"))));

        assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
    }

    @Test
    void theFeaturesTenantIsolationDoesNotGoWithAreRefused() {
        String name = createIsolated();

        assertThrows(InvalidParameterValueException.class, () -> lambda.createFunctionUrlConfig(
                request -> request.functionName(name).authType(FunctionUrlAuthType.AWS_IAM)));
        assertThrows(InvalidParameterValueException.class, () -> lambda.putProvisionedConcurrencyConfig(
                request -> request.functionName(name).qualifier("1").provisionedConcurrentExecutions(1)));
        assertThrows(InvalidParameterValueException.class, () -> lambda.updateFunctionConfiguration(
                request -> request.functionName(name)
                        .snapStart(snapStart -> snapStart.applyOn(SnapStartApplyOn.PUBLISHED_VERSIONS))));
    }

    @Test
    void anUpdateLeavesTheIsolationMode() {
        String name = createIsolated();

        lambda.updateFunctionConfiguration(request -> request.functionName(name).memorySize(256));

        assertEquals(TenantIsolationMode.PER_TENANT, lambda.getFunctionConfiguration(
                request -> request.functionName(name)).tenancyConfig().tenantIsolationMode());
        assertThrows(InvalidParameterValueException.class, () -> invoke(name, null));
    }
}
