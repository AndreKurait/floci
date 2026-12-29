package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ApiGatewayImportApiKeysIntegrationTest {

    /**
     * Botocore sends ImportApiKeys with no Content-Type header at all — only {@code Accept:
     * application/json} — so the handler has to be reachable without one. RestAssured stamps a
     * default Content-Type on any request carrying a body, so this case uses a raw client.
     */
    @Test
    void testImportApiKeysWithoutContentTypeHeader() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + RestAssured.port
                                + "/apikeys?mode=import&format=csv&failonwarnings=false"))
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("Name,Key\nno-content-type-key,no-content-type-secret\n"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(201, response.statusCode(), "ImportApiKeys must dispatch without a Content-Type: " + response.body());
        assertTrue(response.body().contains("\"ids\""), response.body());
    }

    @Test
    void testImportApiKeys() {
        String importedId = given()
                .contentType("text/csv")
                .body("name,value,enabled\nimported-key,secret-value-of-a-key,true\n")
                .when()
                .post("/apikeys?mode=import&format=csv&failonwarnings=false")
                .then()
                .statusCode(201)
                .body("ids", hasSize(1))
                .extract().path("ids[0]");

        given()
                .pathParam("importedId", importedId)
                .when()
                .get("/apikeys/{importedId}?includeValue=true")
                .then()
                .statusCode(200)
                .body("name", Matchers.equalTo("imported-key"))
                .body("value", Matchers.equalTo("secret-value-of-a-key"))
                .body("enabled", Matchers.equalTo(true));
    }

    /** AWS ImportApiKeys uses the TitleCase header {@code Name,Key,Description,Enabled,UsagePlanIds}. */
    @Test
    void testImportApiKeysAcceptsAwsNativeHeader() {
        String importedId = given()
                .contentType("text/csv")
                .body("Name,Key,Description,Enabled,UsagePlanIds\n"
                        + "aws-format-key,aws-format-secret-value,a description,true,\n")
                .when()
                .post("/apikeys?mode=import&format=csv&failonwarnings=false")
                .then()
                .statusCode(201)
                .body("ids", hasSize(1))
                .extract().path("ids[0]");

        given()
                .pathParam("importedId", importedId)
                .when()
                .get("/apikeys/{importedId}?includeValue=true")
                .then()
                .statusCode(200)
                .body("name", equalTo("aws-format-key"))
                .body("value", equalTo("aws-format-secret-value"))
                .body("description", equalTo("a description"))
                .body("enabled", equalTo(true));
    }

    /** Columns are addressed by name, not by position, and a missing Enabled column defaults to true. */
    @Test
    void testImportApiKeysReadsColumnsByNameAndDefaultsEnabled() {
        String importedId = given()
                .contentType("text/csv")
                .body("Key,UsagePlanIds,Name\nreordered-secret-value,,reordered-key\n")
                .when()
                .post("/apikeys?mode=import&format=csv&failonwarnings=false")
                .then()
                .statusCode(201)
                .body("ids", hasSize(1))
                .extract().path("ids[0]");

        given()
                .pathParam("importedId", importedId)
                .when()
                .get("/apikeys/{importedId}?includeValue=true")
                .then()
                .statusCode(200)
                .body("name", equalTo("reordered-key"))
                .body("value", equalTo("reordered-secret-value"))
                .body("enabled", equalTo(true));
    }

    /** The CSV Key column is the key VALUE; AWS generates a distinct id, so it must not be reused as the id. */
    @Test
    void testImportedKeyIdIsDistinctFromKeyValue() {
        String importedId = given()
                .contentType("text/csv")
                .body("Name,Key\ndistinct-id-key,distinct-id-secret-value\n")
                .when()
                .post("/apikeys?mode=import&format=csv&failonwarnings=false")
                .then()
                .statusCode(201)
                .extract().path("ids[0]");

        Assertions.assertNotEquals("distinct-id-secret-value", importedId);

        given()
                .pathParam("importedId", importedId)
                .when()
                .get("/apikeys/{importedId}?includeValue=true")
                .then()
                .statusCode(200)
                .body("id", not(equalTo("distinct-id-secret-value")))
                .body("value", equalTo("distinct-id-secret-value"));
    }

    /** Two records with one value are one key, and the later record sets it. */
    @Test
    void theLaterOfTwoRecordsWithOneValueStands() {
        String id = imported("Name,Key\nwarn-a,duplicate-secret-value\nwarn-b,duplicate-secret-value\n");

        given().queryParam("name", "warn-").when().get("/apikeys").then().statusCode(200)
                .body("item", hasSize(1))
                .body("item[0].id", equalTo(id))
                .body("item[0].name", equalTo("warn-b"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRecordAwsDoesNotTakeIsSkippedAndTheOthersAreStored(boolean failOnWarnings) {
        String prefix = "skip-" + failOnWarnings + "-";
        String warning = "Skipped invalid record: 2. API Key value should be at least 20 characters";

        ValidatableResponse answer = given().contentType("text/csv")
                .body("Name,Key\n" + prefix + "a," + prefix + "0123456789012345\n" + prefix + "b,tooshort1234\n")
                .when().post("/apikeys?mode=import&format=csv&failonwarnings=" + failOnWarnings).then();

        if (failOnWarnings) {
            answer.statusCode(400).body("message", equalTo("Warnings found during import:\n\t" + warning));
        } else {
            answer.statusCode(201).body("ids", hasSize(1)).body("warnings", equalTo(List.of(warning)));
        }
        given().queryParam("name", prefix).when().get("/apikeys").then().statusCode(200)
                .body("item.name", equalTo(List.of(prefix + "a")));
    }

    /** A key imported a second time stays one key: switched off by the file, it opens nothing any more. */
    @Test
    void aKeyValueImportedAgainOverwritesItsKey() {
        String first = imported("Name,Key,Description,Enabled\nagain-first,again-shared-secret-value,imported first,true\n");

        assertEquals(first, imported("Name,Key,Description,Enabled\nagain-second,again-shared-secret-value,,false\n"));

        given().queryParam("name", "again-").when().get("/apikeys").then().statusCode(200)
                .body("item", hasSize(1))
                .body("item[0].id", equalTo(first))
                .body("item[0].name", equalTo("again-second"))
                .body("item[0].description", nullValue())
                .body("item[0].enabled", equalTo(false));
    }

    @Test
    void anImportWithoutAFileOrInAnotherFormatIsRefused() {
        given().contentType("text/csv").when().post("/apikeys?mode=import&format=csv").then().statusCode(400)
                .body("message", equalTo("1 validation error detected: Value null at 'body' failed to satisfy "
                        + "constraint: Member must not be null"));
        given().contentType("text/csv").body("name,key\n").when().post("/apikeys?mode=import&format=json").then()
                .statusCode(400).body("message", equalTo("1 validation error detected: Value 'json' at 'format' "
                        + "failed to satisfy constraint: Member must satisfy enum value set: [csv]"));
    }

    private static String imported(String csv) {
        return given().contentType("text/csv").body(csv).when().post("/apikeys?mode=import&format=csv").then()
                .statusCode(201).body("ids", hasSize(1)).body("warnings", hasSize(0)).extract().path("ids[0]");
    }

    @Test
    void testHeaderWithoutKeyColumnIsRejected() {
        given()
                .contentType("text/csv")
                .body("Name,Description\nno-key,nope\n")
                .when()
                .post("/apikeys?mode=import&format=csv&failonwarnings=false")
                .then()
                .statusCode(400)
                .body("message", equalTo("Missing required column 'Key' "));
    }

    /**
     * A malformed CSV (unterminated quote) fails inside {@code ApiKeyCsvParser.parse} with an
     * {@code IllegalArgumentException}, which no exception mapper handles — only {@code AwsException}
     * is mapped. The request must still answer the modelled 400, not a 500 that escapes the AWS
     * error boundary.
     */
    @Test
    void testMalformedCsvWithUnterminatedQuoteIsRejectedAsBadRequest() {
        given()
                .contentType("text/csv")
                .body("Name,Key\n\"unterminated,secret-value\n")
                .when()
                .post("/apikeys?mode=import&format=csv&failonwarnings=false")
                .then()
                .statusCode(400)
                .body("message", equalTo("Invalid API Key import content specified for format: csv"));
    }

    @Test
    void aKeyOutsideAwsLimitsIsNotCreated() {
        refusedKey("limit-short", "k".repeat(19), "API Key value should be at least 20 characters");
        refusedKey("limit-long", "k".repeat(129), "API Key value exceeds maximum size of 128 characters");
        refusedKey("limit-space", "k".repeat(127) + " ",
                "Invalid API Key value specified. Must not have leading or trailing space.");
        refusedKey("limit-name" + "n".repeat(1015), "k".repeat(20),
                "Invalid API Key name, can be at most 1024 characters.");

        given().queryParam("name", "limit-").when().get("/apikeys").then().statusCode(200).body("item", hasSize(0));
    }

    private static void refusedKey(String name, String value, String message) {
        given().contentType("application/json").body(Map.of("name", name, "value", value)).when().post("/apikeys")
                .then().statusCode(400).body("message", equalTo(message));
    }
}
