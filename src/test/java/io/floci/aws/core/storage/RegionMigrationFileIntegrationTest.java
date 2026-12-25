package io.floci.aws.core.storage;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * Floci started in hybrid mode with a mapping for a store nobody used. Earlier versions wrote a file for such a store
 * at a shutdown, so a mapping they took is still taken after the upgrade.
 */
@QuarkusTest
@TestProfile(RegionMigrationFileIntegrationTest.EarlierDirectory.class)
class RegionMigrationFileIntegrationTest {

    static final String UNUSED = "cloudhsmv2-clusters.json";

    @Test
    void aMappingForAnUnusedStoreOfAnEarlierVersionIsTaken() {
        given()
            .contentType("application/json")
            .body("{\"Name\":\"after-the-upgrade\"}")
        .when()
            .post("/applications")
        .then()
            .statusCode(201);
    }

    public static class EarlierDirectory implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return overrides(true);
        }
    }

    static Map<String, String> overrides(boolean unusedHasFile) {
        try {
            Path directory = Files.createTempDirectory(Files.createDirectories(Path.of("target")), "region-migration");
            Path data = Files.createDirectory(directory.resolve("data"));
            if (unusedHasFile) {
                Files.writeString(data.resolve(UNUSED), "{ }");
            }
            Path mappings = Files.writeString(directory.resolve("mappings.json"), """
                    [{"file": "%s", "accountId": "000000000000", "sourceRegion": "us-east-1",
                      "sourceKey": "lab-cd-1/item", "targetRegion": "lab-cd-1", "targetKey": "item"}]
                    """.formatted(UNUSED));
            return Map.of("floci.storage.mode", "hybrid", "floci.storage.persistent-path", data.toString(),
                    "floci.storage.region-migration-file", mappings.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
