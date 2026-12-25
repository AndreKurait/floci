package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/**
 * A REST API's {@code version}, {@code disableExecuteApiEndpoint}, {@code binaryMediaTypes},
 * {@code securityPolicy} and {@code endpointAccessMode}: kept on create, reported by GetRestApi, and
 * changed by UpdateRestApi patches ({@code add} and {@code remove /binaryMediaTypes/<type>} with a slash
 * written as {@code ~1}).
 *
 * @see <a href="https://docs.aws.amazon.com/apigateway/latest/api/API_RestApi.html">RestApi</a>
 */
@QuarkusTest
class ApiGatewayRestApiSettingsIntegrationTest {

    private final List<String> apiIds = new ArrayList<>();

    @AfterEach
    void deleteApis() {
        apiIds.forEach(id -> given().delete("/restapis/" + id).then().statusCode(202));
        apiIds.clear();
    }

    private String createApi(Map<String, Object> body) {
        String id = given().contentType(ContentType.JSON).body(body).post("/restapis")
                .then().statusCode(201).extract().path("id");
        apiIds.add(id);
        return id;
    }

    @SafeVarargs
    private ValidatableResponse patch(String apiId, Map<String, String>... operations) {
        return given().contentType(ContentType.JSON)
                .body(Map.of("patchOperations", List.of(operations)))
                .patch("/restapis/" + apiId).then();
    }

    private ValidatableResponse get(String apiId) {
        return given().get("/restapis/" + apiId).then().statusCode(200);
    }

    @Test
    void createRestApiKeepsItsVersionExecuteApiSwitchAndBinaryMediaTypes() {
        String apiId = createApi(Map.of("name", "settings-create", "version", "2024-01",
                "disableExecuteApiEndpoint", true,
                "binaryMediaTypes", List.of("image/png", "application/octet-stream")));

        get(apiId)
                .body("version", equalTo("2024-01"))
                .body("disableExecuteApiEndpoint", equalTo(true))
                .body("binaryMediaTypes", containsInAnyOrder("image/png", "application/octet-stream"));
    }

    @Test
    void createRestApiWithoutThemReportsNoVersionAndTheExecuteApiEndpointEnabled() {
        String apiId = createApi(Map.of("name", "settings-defaults"));

        get(apiId)
                .body("$", not(hasKey("version")))
                .body("disableExecuteApiEndpoint", equalTo(false))
                .body("$", not(hasKey("binaryMediaTypes")));
    }

    @Test
    void updateRestApiReplacesVersionAndTheExecuteApiSwitch() {
        String apiId = createApi(Map.of("name", "settings-replace", "version", "1"));

        patch(apiId,
                Map.of("op", "replace", "path", "/version", "value", "2"),
                Map.of("op", "replace", "path", "/disableExecuteApiEndpoint", "value", "true"))
                .statusCode(200)
                .body("version", equalTo("2"))
                .body("disableExecuteApiEndpoint", equalTo(true));

        get(apiId).body("version", equalTo("2")).body("disableExecuteApiEndpoint", equalTo(true));

        patch(apiId, Map.of("op", "replace", "path", "/disableExecuteApiEndpoint", "value", "false"))
                .statusCode(200)
                .body("disableExecuteApiEndpoint", equalTo(false));
    }

    @Test
    void updateRestApiRejectsAnExecuteApiSwitchThatIsNotABooleanAndChangesNothing() {
        String apiId = createApi(Map.of("name", "settings-invalid", "version", "1"));

        patch(apiId,
                Map.of("op", "replace", "path", "/version", "value", "2"),
                Map.of("op", "replace", "path", "/disableExecuteApiEndpoint", "value", "maybe"))
                .statusCode(400);

        get(apiId).body("version", equalTo("1")).body("disableExecuteApiEndpoint", equalTo(false));
    }

    @Test
    void createRestApiRejectsAnExecuteApiSwitchThatIsNotABoolean() {
        given().contentType(ContentType.JSON)
                .body(Map.of("name", "settings-create-invalid", "disableExecuteApiEndpoint", "maybe"))
                .post("/restapis")
                .then().statusCode(400);
    }

    @Test
    void updateRestApiAddsAndRemovesBinaryMediaTypes() {
        String apiId = createApi(Map.of("name", "settings-binary",
                "binaryMediaTypes", List.of("image/png")));

        patch(apiId,
                Map.of("op", "add", "path", "/binaryMediaTypes/image~1jpeg"),
                Map.of("op", "add", "path", "/binaryMediaTypes/application~1octet-stream"))
                .statusCode(200)
                .body("binaryMediaTypes", contains("image/png", "image/jpeg", "application/octet-stream"));

        patch(apiId, Map.of("op", "remove", "path", "/binaryMediaTypes/image~1png"))
                .statusCode(200)
                .body("binaryMediaTypes", contains("image/jpeg", "application/octet-stream"));

        get(apiId).body("binaryMediaTypes", contains("image/jpeg", "application/octet-stream"));
    }

    @Test
    void updateRestApiAddingATypeItAlreadyHasOrRemovingOneItLacksIsNotAnError() {
        String apiId = createApi(Map.of("name", "settings-binary-idempotent",
                "binaryMediaTypes", List.of("image/png")));

        patch(apiId,
                Map.of("op", "add", "path", "/binaryMediaTypes/image~1png"),
                Map.of("op", "remove", "path", "/binaryMediaTypes/text~1plain"))
                .statusCode(200)
                .body("binaryMediaTypes", contains("image/png"));
    }

    @Test
    void updateRestApiThatDoesNotTouchTheBinaryMediaTypesLeavesThem() {
        String apiId = createApi(Map.of("name", "settings-binary-untouched",
                "binaryMediaTypes", List.of("image/png")));

        patch(apiId, Map.of("op", "replace", "path", "/description", "value", "changed"))
                .statusCode(200)
                .body("binaryMediaTypes", contains("image/png"));
    }

    @Test
    void createRestApiKeepsItsSecurityPolicyAndEndpointAccessMode() {
        String apiId = createApi(Map.of("name", "settings-security",
                "securityPolicy", "SecurityPolicy_TLS13_1_2_2021_06", "endpointAccessMode", "STRICT"));

        get(apiId)
                .body("securityPolicy", equalTo("SecurityPolicy_TLS13_1_2_2021_06"))
                .body("endpointAccessMode", equalTo("STRICT"));
    }

    @Test
    void createRestApiWithoutThemReportsNeitherSecurityPolicyNorEndpointAccessMode() {
        String apiId = createApi(Map.of("name", "settings-security-defaults"));

        get(apiId)
                .body("$", not(hasKey("securityPolicy")))
                .body("$", not(hasKey("endpointAccessMode")));
    }

    @Test
    void updateRestApiReplacesItsSecurityPolicyAndEndpointAccessModeAndClearsThemWithoutAValue() {
        String apiId = createApi(Map.of("name", "settings-security-replace",
                "securityPolicy", "TLS_1_2", "endpointAccessMode", "BASIC"));

        patch(apiId,
                Map.of("op", "replace", "path", "/securityPolicy", "value", "SecurityPolicy_TLS13_1_3_2025_09"),
                Map.of("op", "replace", "path", "/endpointAccessMode", "value", "STRICT"))
                .statusCode(200)
                .body("securityPolicy", equalTo("SecurityPolicy_TLS13_1_3_2025_09"))
                .body("endpointAccessMode", equalTo("STRICT"));
        get(apiId)
                .body("securityPolicy", equalTo("SecurityPolicy_TLS13_1_3_2025_09"))
                .body("endpointAccessMode", equalTo("STRICT"));

        patch(apiId,
                Map.of("op", "replace", "path", "/securityPolicy"),
                Map.of("op", "replace", "path", "/endpointAccessMode", "value", ""))
                .statusCode(200)
                .body("$", not(hasKey("securityPolicy")))
                .body("$", not(hasKey("endpointAccessMode")));
    }

    @Test
    void updateRestApiThatDoesNotTouchTheSecurityPolicyLeavesItAndTheEndpointAccessMode() {
        String apiId = createApi(Map.of("name", "settings-security-untouched",
                "securityPolicy", "TLS_1_2", "endpointAccessMode", "BASIC"));

        patch(apiId, Map.of("op", "replace", "path", "/description", "value", "changed"))
                .statusCode(200)
                .body("securityPolicy", equalTo("TLS_1_2"))
                .body("endpointAccessMode", equalTo("BASIC"));
    }

    @Test
    void updateRestApiRejectsAnEndpointAccessModeThatIsNeitherBasicNorStrictAndChangesNothing() {
        String apiId = createApi(Map.of("name", "settings-security-invalid",
                "securityPolicy", "TLS_1_2", "endpointAccessMode", "BASIC"));

        patch(apiId,
                Map.of("op", "replace", "path", "/securityPolicy", "value", "SecurityPolicy_TLS13_1_3_2025_09"),
                Map.of("op", "replace", "path", "/endpointAccessMode", "value", "LAX"))
                .statusCode(400);

        get(apiId)
                .body("securityPolicy", equalTo("TLS_1_2"))
                .body("endpointAccessMode", equalTo("BASIC"));
    }

    @Test
    void createRestApiRejectsAnEndpointAccessModeThatIsNeitherBasicNorStrict() {
        given().contentType(ContentType.JSON)
                .body(Map.of("name", "settings-security-create-invalid", "endpointAccessMode", "LAX"))
                .post("/restapis")
                .then().statusCode(400);
    }

    @Test
    void createRestApiRejectsABlankSecurityPolicy() {
        given().contentType(ContentType.JSON)
                .body(Map.of("name", "settings-security-create-blank", "securityPolicy", " "))
                .post("/restapis")
                .then().statusCode(400);
    }

    /** Swagger 2.0 has the extension at the top of the definition, OpenAPI 3.0 at its servers. */
    @ParameterizedTest
    @ValueSource(strings = {
            "'swagger':'2.0','x-amazon-apigateway-endpoint-configuration':{'disableExecuteApiEndpoint':true}",
            "'openapi':'3.0.1','servers':[{'url':'/','x-amazon-apigateway-endpoint-configuration':"
                    + "{'disableExecuteApiEndpoint':true}}]",
            "'openapi':'3.0.1','servers':[{'x-amazon-apigateway-endpoint-configuration':"
                    + "{'disableExecuteApiEndpoint':true}},{'url':'/v2','x-amazon-apigateway-endpoint-configuration':"
                    + "{'disableExecuteApiEndpoint':false}}]"})
    void anImportedDefinitionDisablesTheExecuteApiEndpoint(String version) {
        String definition = definition(version);
        String made = importApi(definition, Map.of());
        String updated = createApi(Map.of("name", "settings-put"));

        get(made).body("disableExecuteApiEndpoint", equalTo(true));
        put(updated, definition).body("disableExecuteApiEndpoint", equalTo(true));
        // A definition that does not say leaves it.
        put(updated, definition("'openapi':'3.0.1'")).body("disableExecuteApiEndpoint", equalTo(true));
        put(updated, definition.replace("true", "false")).body("disableExecuteApiEndpoint", equalTo(false));
    }

    @Test
    void anImportMakesAnApiOfTheEndpointTypeItAsksForWithTheSettingsOfItsDefinition() {
        String apiId = importApi(definition("""
                'openapi':'3.0.1','x-amazon-apigateway-security-policy':'SecurityPolicy_TLS13_1_3_2025_09',
                'x-amazon-apigateway-endpoint-access-mode':'STRICT','servers':[{'url':'/',
                'x-amazon-apigateway-endpoint-configuration':{'vpcEndpointIds':['vpce-1','vpce-2']}}]"""),
                Map.of("endpointConfigurationTypes", "PRIVATE"));

        get(apiId)
                .body("endpointConfiguration.types", contains("PRIVATE"))
                .body("endpointConfiguration.vpcEndpointIds", contains("vpce-1", "vpce-2"))
                .body("disableExecuteApiEndpoint", equalTo(false))
                .body("securityPolicy", equalTo("SecurityPolicy_TLS13_1_3_2025_09"))
                .body("endpointAccessMode", equalTo("STRICT"));
    }

    @Test
    void anImportWithAnUnknownEndpointTypeIsRefused() {
        given().contentType(ContentType.JSON).body(definition("'openapi':'3.0.1'"))
                .queryParam("mode", "import").queryParam("endpointConfigurationTypes", "LOCAL").post("/restapis")
                .then().statusCode(400);
    }

    private static String definition(String members) {
        return "{%s,'info':{'title':'settings-import','version':'1'},'paths':{}}".formatted(members)
                .replace('\'', '"');
    }

    private String importApi(String definition, Map<String, String> parameters) {
        String id = given().contentType(ContentType.JSON).body(definition).queryParam("mode", "import")
                .queryParams(parameters).post("/restapis").then().statusCode(201).extract().path("id");
        apiIds.add(id);
        return id;
    }

    private static ValidatableResponse put(String apiId, String definition) {
        return given().contentType(ContentType.JSON).body(definition).put("/restapis/" + apiId)
                .then().statusCode(200);
    }
}
