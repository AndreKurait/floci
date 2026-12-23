package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ApiGatewayOpenApiWarningsIntegrationTest {

    private static final String SPEC = """
            {"openapi":"3.0.1","info":{"title":"WarningsAPI","version":"1.0"},
             "paths":{"/p":{"get":{"security":"not-an-array",
               "responses":{"200":{"description":"ok"}}}}}}
            """;
    private static final String CLEAN_SPEC = SPEC.replace("\"security\":\"not-an-array\",", "");
    /** A warning from the parser that is not about security: a response schema that does not exist. */
    private static final String WARNING_SPEC = CLEAN_SPEC.replace("\"responses\":{\"200\":{\"description\":\"ok\"}}",
            "\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":"
                    + "{\"$ref\":\"#/components/schemas/Missing\"}}}}}");
    /** As in the template of a stack that sets FailOnWarnings and is created on AWS. */
    private static final String SWAGGER_WITHOUT_AWS_WARNING = """
            {"swagger":"2.0","info":{"title":"QuietAPI","version":"1.0"},
             "paths":{"/p":{"post":{"parameters":[
               {"in":"body","required":true,"schema":{"$ref":"#/definitions/Request"}}],
               "responses":{"200":{"description":"ok"}}}}},
             "definitions":{"Request":{"type":"object","title":"Request",
               "properties":{"id":"string","token":{"type":"string"}},"required":["id"]}}}
            """;

    @Test
    void lenientImportReturnsAndPersistsParserWarnings() {
        String id = given().queryParam("mode", "import").body(WARNING_SPEC).post("/restapis")
                .then().statusCode(201).body("warnings", not(empty()))
                .extract().path("id");
        try {
            given().get("/restapis/" + id).then().statusCode(200)
                    .body("warnings", not(empty()));
        } finally {
            given().delete("/restapis/" + id).then().statusCode(202);
        }
    }

    @Test
    void strictImportDoesNotCreateAnApi() {
        List<String> before = apiIds();
        given().queryParam("mode", "import").queryParam("failonwarnings", true)
                .body(SPEC).post("/restapis").then().statusCode(400)
                .body("__type", containsString("BadRequestException"))
                .body("message", containsString("security"));
        assertEquals(before, apiIds());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void strictImportTakesWhatAwsImportsWithoutAWarning(boolean yaml) {
        String spec = yaml ? JacksonConfig.yamlMapper().writeValueAsString(
                JacksonConfig.jsonMapper().readTree(SWAGGER_WITHOUT_AWS_WARNING)) : SWAGGER_WITHOUT_AWS_WARNING;
        String id = given().queryParam("mode", "import").queryParam("failonwarnings", true).body(spec).post("/restapis")
                .then().statusCode(201).extract().path("id");
        try {
            List<String> warnings = given().get("/restapis/" + id).then().statusCode(200).extract().path("warnings");
            assertTrue(warnings == null || warnings.isEmpty(), () -> warnings.toString());
            given().get("/restapis/" + id + "/models/Request").then().statusCode(200);
            given().queryParam("mode", "overwrite").queryParam("failonwarnings", true)
                    .body(spec).put("/restapis/" + id).then().statusCode(200);
        } finally {
            given().delete("/restapis/" + id).then().statusCode(202);
        }
    }

    /** Only a body parameter needs no name, and only a property may be no schema object. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"in":"body","required":true,"schema":{"$ref":"#/definitions/Request"}} | {"in":"query","type":"string"} | name is missing
            "properties":{"id":"string","token":{"type":"string"}} | "properties":["id"] | properties is not of type
            """)
    void strictImportStillRefusesWhatOnlyLooksAlike(String quiet, String warned, String message) {
        given().queryParam("mode", "import").queryParam("failonwarnings", true)
                .body(SWAGGER_WITHOUT_AWS_WARNING.replace(quiet, warned)).post("/restapis")
                .then().statusCode(400).body("message", containsString(message));
    }

    @Test
    void strictOverwritePreservesApiMetadataAndResources() {
        String id = importCleanApi();
        try {
            String resourcesBefore = given().get("/restapis/" + id + "/resources")
                    .then().statusCode(200).extract().asString();
            given().queryParam("mode", "overwrite").queryParam("failonwarnings", true)
                    .body(SPEC.replace("WarningsAPI", "RejectedAPI"))
                    .put("/restapis/" + id).then().statusCode(400);
            given().get("/restapis/" + id).then().statusCode(200)
                    .body("name", not("RejectedAPI"));
            assertEquals(resourcesBefore, given().get("/restapis/" + id + "/resources")
                    .then().statusCode(200).extract().asString());
        } finally {
            given().delete("/restapis/" + id).then().statusCode(202);
        }
    }

    @Test
    void lenientOverwriteReturnsWarningsAndCleanOverwriteClearsThem() {
        String id = importCleanApi();
        try {
            given().queryParam("mode", "overwrite").queryParam("failonwarnings", false)
                    .body(WARNING_SPEC).put("/restapis/" + id).then().statusCode(200)
                    .body("warnings", not(empty()));
            given().queryParam("mode", "overwrite").queryParam("failonwarnings", true)
                    .body(CLEAN_SPEC).put("/restapis/" + id).then().statusCode(200);
            List<String> warnings = given().get("/restapis/" + id).then().statusCode(200)
                    .extract().path("warnings");
            assertFalse(warnings != null && !warnings.isEmpty());
        } finally {
            given().delete("/restapis/" + id).then().statusCode(202);
        }
    }

    private static String importCleanApi() {
        return given().queryParam("mode", "import").queryParam("failonwarnings", true)
                .body(CLEAN_SPEC).post("/restapis").then().statusCode(201)
                .body("id", notNullValue()).extract().path("id");
    }

    private static List<String> apiIds() {
        return given().get("/restapis?limit=500").then().statusCode(200).extract().path("item.id");
    }

    @Test
    void anyMethodWarningsAreAlsoReturned() {
        String id = given().queryParam("mode", "import")
                .body(WARNING_SPEC.replace("\"get\"", "\"x-amazon-apigateway-any-method\""))
                .post("/restapis").then().statusCode(201)
                .body("warnings", not(empty())).extract().path("id");
        given().delete("/restapis/" + id).then().statusCode(202);
    }

    @Test
    void strictAnyMethodImportDoesNotCreateAnApi() {
        List<String> before = apiIds();
        given().queryParam("mode", "import").queryParam("failonwarnings", true)
                .body(SPEC.replace("\"get\"", "\"x-amazon-apigateway-any-method\""))
                .post("/restapis").then().statusCode(400)
                .body("message", containsString("security"));
        assertEquals(before, apiIds());
    }

    @Test
    void aScopeThatIsNotAListIsRefusedNotDropped() {
        // The parser leaves a requirement whose scopes are not a list out of the operation, so without this check the
        // method is created with no authorizer and is public.
        String spec = """
                {"openapi":"3.0.1","info":{"title":"ScopeApi","version":"1.0"},
                 "components":{"securitySchemes":{"sigv4":{"type":"apiKey","name":"Authorization","in":"header",
                   "x-amazon-apigateway-authtype":"awsSigv4"}}},
                 "paths":{"/p":{"get":{"security":[{"sigv4":"orders/read"}],
                   "responses":{"200":{"description":"ok"}}}}}}
                """;
        List<String> before = apiIds();
        given().queryParam("mode", "import").body(spec).post("/restapis")
                .then().statusCode(400).body("message", containsString("security"));
        assertEquals(before, apiIds());
    }

    @Test
    void aRequirementThatIsNotAnObjectIsRefusedNotDropped() {
        // The parser leaves a requirement that is not an object out of the operation without a message, and the method
        // would then be created with no authorizer, so it is public.
        String spec = """
                {"openapi":"3.0.1","info":{"title":"NotAnObjectApi","version":"1.0"},
                 "components":{"securitySchemes":{"sigv4":{"type":"apiKey","name":"Authorization","in":"header",
                   "x-amazon-apigateway-authtype":"awsSigv4"}}},
                 "paths":{"/p":{"get":{"security":["sigv4"],
                   "responses":{"200":{"description":"ok"}}}}}}
                """;
        List<String> before = apiIds();
        given().queryParam("mode", "import").body(spec).post("/restapis")
                .then().statusCode(400).body("message", containsString("security"));
        assertEquals(before, apiIds());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"not-an-array\"", "42", "{\"sigv4\":[]}", "null"})
    void aSecurityThatIsNotAnArrayIsRefusedWhetherOrNotWarningsFail(String security) {
        String spec = SPEC.replace("\"security\":\"not-an-array\"", "\"security\":" + security);
        List<String> before = apiIds();
        given().queryParam("mode", "import").body(spec).post("/restapis")
                .then().statusCode(400).body("message", containsString("security"));
        given().queryParam("mode", "import").queryParam("failonwarnings", false).body(spec).post("/restapis")
                .then().statusCode(400).body("message", containsString("security"));
        assertEquals(before, apiIds());
    }

    @Test
    void aDocumentSecurityThatIsNotAnArrayIsRefused() {
        String spec = CLEAN_SPEC.replace("\"openapi\":\"3.0.1\",", "\"openapi\":\"3.0.1\",\"security\":\"x\",");
        List<String> before = apiIds();
        given().queryParam("mode", "import").body(spec).post("/restapis")
                .then().statusCode(400).body("message", containsString("security"));
        assertEquals(before, apiIds());
    }

    @Test
    void anOverwriteWithASecurityThatIsNotAnArrayLeavesTheApiAsItWas() {
        String id = importCleanApi();
        try {
            String resourcesBefore = given().get("/restapis/" + id + "/resources")
                    .then().statusCode(200).extract().asString();
            given().queryParam("mode", "overwrite").queryParam("failonwarnings", false)
                    .body(SPEC).put("/restapis/" + id).then().statusCode(400)
                    .body("message", containsString("security"));
            assertEquals(resourcesBefore, given().get("/restapis/" + id + "/resources")
                    .then().statusCode(200).extract().asString());
        } finally {
            given().delete("/restapis/" + id).then().statusCode(202);
        }
    }
}
