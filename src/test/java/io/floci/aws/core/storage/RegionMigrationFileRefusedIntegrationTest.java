package io.floci.aws.core.storage;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * Floci started with a mapping that names no file in its data directory, as a mistyped name does: the services with
 * regional stores answer with an error, instead of leaving the records in the wrong Region. The others work.
 */
@QuarkusTest
@TestProfile(RegionMigrationFileRefusedIntegrationTest.NewDirectory.class)
class RegionMigrationFileRefusedIntegrationTest {

    @Test
    void aMappingThatNamesNoStoredFileStopsTheServicesWithRegionalStores() {
        given()
            .contentType("application/json")
            .body("{\"Name\":\"never-stored\"}")
        .when()
            .post("/applications")
        .then()
            .statusCode(500);

        given()
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "AmazonSSM.DescribeParameters")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    public static class NewDirectory implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return RegionMigrationFileIntegrationTest.overrides(false);
        }
    }
}
