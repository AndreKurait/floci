package io.floci.aws.services.apigateway;

import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EchoedTenants;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.TenantIsolationMode;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.REGION;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.apiGateway;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.createLambdaRestApi;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * A REST API in front of a function with tenant isolation: its integration maps the tenant to the header
 * {@code X-Amz-Tenant-Id} of the invocation
 * (https://docs.aws.amazon.com/lambda/latest/dg/tenant-isolation-invoke.html).
 */
@QuarkusTest
class ApiGatewayLambdaTenantIntegrationTest {

    private static final String TENANT = "integration.request.header.X-Amz-Tenant-Id";

    @InjectMock
    LambdaRuntimeLauncher launcher;

    private final String function = "tenants-" + UUID.randomUUID().toString().substring(0, 8);
    private LambdaClient lambda;
    private String functionArn;
    private String apiId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createFunction() {
        EchoedTenants.startWith(launcher);
        lambda = AwsTestClients.create(LambdaClient.builder(), ApiGatewayLambdaFixtures.ACCOUNT, Region.of(REGION));
        functionArn = lambda.createFunction(request -> request.functionName(function).runtime("nodejs22.x")
                .handler("index.handler").role("arn:aws:iam::000000000000:role/r")
                .tenancyConfig(tenancy -> tenancy.tenantIsolationMode(TenantIsolationMode.PER_TENANT))
                .code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 1;"))))).functionArn();
    }

    @AfterEach
    void deleteApiAndFunction() {
        if (apiId != null) {
            apiGateway().delete("/restapis/" + apiId).then().statusCode(202);
        }
        lambda.deleteFunction(request -> request.functionName(function));
        lambda.close();
    }

    private void createApi(String type, Map<String, String> mappings) {
        apiId = createLambdaRestApi("/items", "GET", "NONE", type, functionArn, null, mappings);
    }

    private ValidatableResponse call(String header, String value) {
        return given().header(header, value).when().get("/execute-api/" + apiId + "/test/items?customer=initech").then();
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {
            "AWS_PROXY, integration.request.header.X-Amz-Tenant-Id, method.request.header.x-customer, acme",
            "AWS_PROXY, integration.request.header.x-amz-tenant-id, method.request.header.x-customer, acme",
            "AWS_PROXY, integration.request.header.X-Amz-Tenant-Id, method.request.querystring.customer, initech",
            "AWS_PROXY, integration.request.header.X-Amz-Tenant-Id, 'globex', globex",
            "AWS, integration.request.header.X-Amz-Tenant-Id, method.request.header.x-customer, acme",
            "AWS, integration.request.header.X-Amz-Tenant-Id, 'globex', globex"})
    void theMappedValueIsTheTenant(String type, String destination, String source, String tenant) {
        createApi(type, Map.of(destination, source));

        call("x-customer", "acme").statusCode(200).body(containsString(tenant));
    }

    @Test
    void aClientsOwnTenantHeaderNamesNoTenant() {
        createApi("AWS_PROXY", Map.of());

        call("X-Amz-Tenant-Id", "acme").statusCode(greaterThanOrEqualTo(400));

        verify(launcher, never()).launch(any());
    }

    /** A custom integration answers what Lambda refuses with its default integration response, here a 200. */
    @Test
    void aClientsOwnTenantHeaderNamesNoTenantToACustomIntegration() {
        createApi("AWS", Map.of());

        call("X-Amz-Tenant-Id", "acme").body(containsString("InvalidParameterValueException"));

        verify(launcher, never()).launch(any());
    }

    @Test
    void aMappingWinsOverAClientsOwnTenantHeader() {
        createApi("AWS_PROXY", Map.of(TENANT, "'globex'"));

        call("X-Amz-Tenant-Id", "acme").statusCode(200).body(containsString("globex"));
    }

    @Test
    void aMappingWhoseSourceTheRequestLacksNamesNoTenant() {
        createApi("AWS_PROXY", Map.of(TENANT, "method.request.header.x-customer"));

        call("X-Amz-Tenant-Id", "acme").statusCode(greaterThanOrEqualTo(400));

        verify(launcher, never()).launch(any());
    }
}
