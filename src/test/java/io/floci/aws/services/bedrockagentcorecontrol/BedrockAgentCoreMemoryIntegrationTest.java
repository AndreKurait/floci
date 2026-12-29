package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BedrockAgentCoreMemoryIntegrationTest {

    private static String key;
    private static String memoryId;
    private static String settingsMemoryId;

    @Test
    @Order(1)
    void createMemory() {
        key = createKey("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        memoryId = given().contentType("application/json")
                .body("""
                        {
                          "name": "myMemory",
                          "eventExpiryDuration": 30,
                          "encryptionKeyArn": "%s",
                          "memoryExecutionRoleArn": "arn:aws:iam::000000000000:role/mem-role",
                          "tags": {"team": "core"}
                        }""".formatted(key))
                .when().post("/memories/create")
                .then().statusCode(202)
                .body("memory.id", notNullValue())
                .body("memory.name", equalTo("myMemory"))
                .body("memory.status", equalTo("ACTIVE"))
                .body("memory.arn", containsString(":memory/"))
                .body("memory.encryptionKeyArn", equalTo(key))
                .body("memory.memoryExecutionRoleArn", equalTo("arn:aws:iam::000000000000:role/mem-role"))
                // The AWS Memory shape has no tags field; tags surface only via ListTagsForResource.
                .body("memory.tags", nullValue())
                .extract().path("memory.id");
    }

    @Test
    @Order(2)
    void getAndListMemory() {
        given().when().get("/memories/" + memoryId + "/details")
                .then().statusCode(200)
                .body("memory.name", equalTo("myMemory"))
                .body("memory.eventExpiryDuration", equalTo(30))
                .body("memory.encryptionKeyArn", equalTo(key))
                .body("memory.memoryExecutionRoleArn", equalTo("arn:aws:iam::000000000000:role/mem-role"));

        given().contentType("application/json").body("{}")
                .when().post("/memories/")
                .then().statusCode(200)
                .body("memories.id", hasItem(memoryId))
                // ListMemories returns slim summaries without the create-time fields.
                .body("memories.encryptionKeyArn", hasItem(nullValue()));
    }

    @Test
    @Order(3)
    void updateMemory() {
        given().contentType("application/json")
                .body("{\"description\":\"updated\",\"eventExpiryDuration\":60,"
                        + "\"memoryExecutionRoleArn\":\"arn:aws:iam::000000000000:role/mem-role-2\"}")
                .when().put("/memories/" + memoryId + "/update")
                .then().statusCode(202)
                .body("memory.description", equalTo("updated"))
                .body("memory.eventExpiryDuration", equalTo(60))
                .body("memory.memoryExecutionRoleArn", equalTo("arn:aws:iam::000000000000:role/mem-role-2"));

        given().when().get("/memories/" + memoryId + "/details")
                .then().statusCode(200)
                .body("memory.eventExpiryDuration", equalTo(60))
                .body("memory.memoryExecutionRoleArn", equalTo("arn:aws:iam::000000000000:role/mem-role-2"))
                .body("memory.encryptionKeyArn", equalTo(key));
    }

    @Test
    @Order(4)
    void updateMemoryRejectsOutOfRangeExpiryWithoutPartialMutation() {
        given().contentType("application/json")
                .body("{\"description\":\"should-not-stick\",\"eventExpiryDuration\":2}")
                .when().put("/memories/" + memoryId + "/update")
                .then().statusCode(400);

        // The rejected update must not have applied any of its fields.
        given().when().get("/memories/" + memoryId + "/details")
                .then().statusCode(200)
                .body("memory.description", equalTo("updated"))
                .body("memory.eventExpiryDuration", equalTo(60));
    }

    @Test
    @Order(5)
    void deleteMemory() {
        given().when().delete("/memories/" + memoryId + "/delete")
                .then().statusCode(202)
                .body("status", equalTo("DELETING"));

        given().when().get("/memories/" + memoryId + "/details")
                .then().statusCode(404);
    }

    @Test
    @Order(6)
    void createMemoryRequiresExpiry() {
        given().contentType("application/json").body("{\"name\":\"noExpiry\"}")
                .when().post("/memories/create")
                .then().statusCode(400);
    }

    @Test
    @Order(7)
    void eventExpiryDurationBoundaries() {
        // In range (3..365) → accepted.
        for (int v : new int[]{3, 365}) {
            given().contentType("application/json")
                    .body("{\"name\":\"memOk" + v + "\",\"eventExpiryDuration\":" + v + "}")
                    .when().post("/memories/create").then().statusCode(202);
        }
        // Out of range → 400.
        for (int v : new int[]{2, 366}) {
            given().contentType("application/json")
                    .body("{\"name\":\"memBad" + v + "\",\"eventExpiryDuration\":" + v + "}")
                    .when().post("/memories/create").then().statusCode(400);
        }
    }

    @Test
    @Order(8)
    void createMemoryStoresAndReturnsItsSettings() {
        settingsMemoryId = given().contentType("application/json")
                .body("""
                        {
                          "name": "settingsMemory",
                          "eventExpiryDuration": 30,
                          "indexedKeys": [{"key": "tier", "type": "STRING"}],
                          "namespaceKeys": [{"key": "team", "validation": {"allowedValues": ["a-b_c", "d"]}}],
                          "streamDeliveryResources": {"resources": [{"kinesis": {
                              "dataStreamArn": "arn:aws:kinesis:us-east-1:000000000000:stream/records",
                              "contentConfigurations": [{"type": "MEMORY_RECORDS", "level": "FULL_CONTENT"}]}}]}
                        }""")
                .when().post("/memories/create")
                .then().statusCode(202)
                .body("memory.indexedKeys[0].key", equalTo("tier"))
                .extract().path("memory.id");

        given().when().get("/memories/" + settingsMemoryId + "/details")
                .then().statusCode(200)
                .body("memory.indexedKeys[0].key", equalTo("tier"))
                .body("memory.indexedKeys[0].type", equalTo("STRING"))
                .body("memory.namespaceKeys[0].key", equalTo("team"))
                .body("memory.namespaceKeys[0].validation.allowedValues", hasItem("a-b_c"))
                .body("memory.streamDeliveryResources.resources[0].kinesis.dataStreamArn",
                        equalTo("arn:aws:kinesis:us-east-1:000000000000:stream/records"))
                .body("memory.streamDeliveryResources.resources[0].kinesis.contentConfigurations[0].level",
                        equalTo("FULL_CONTENT"));
    }

    @Test
    @Order(9)
    void updateMemoryAddsIndexedKeysAndReplacesNamespaceKeys() {
        given().contentType("application/json")
                .body("""
                        {
                          "addIndexedKeys": [{"key": "tier", "type": "NUMBER"}, {"key": "region", "type": "STRING"}],
                          "namespaceKeys": [{"key": "env"}]
                        }""")
                .when().put("/memories/" + settingsMemoryId + "/update")
                .then().statusCode(202);

        given().when().get("/memories/" + settingsMemoryId + "/details")
                .then().statusCode(200)
                .body("memory.indexedKeys.key", equalTo(List.of("tier", "region")))
                .body("memory.indexedKeys[0].type", equalTo("STRING"))
                .body("memory.namespaceKeys.key", equalTo(List.of("env")))
                .body("memory.streamDeliveryResources.resources[0].kinesis.contentConfigurations[0].type",
                        equalTo("MEMORY_RECORDS"));
    }

    @Test
    @Order(10)
    void updateMemoryRefusesASettingOutsideTheApiLimitsAndChangesNothing() {
        given().contentType("application/json")
                .body("""
                        {"description": "should-not-stick", "addIndexedKeys": [{"key": "x", "type": "DATE"}]}""")
                .when().put("/memories/" + settingsMemoryId + "/update")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("addIndexedKeys[0].type"));

        given().when().get("/memories/" + settingsMemoryId + "/details")
                .then().statusCode(200)
                .body("memory.description", nullValue())
                .body("memory.indexedKeys.key", equalTo(List.of("tier", "region")));
    }

    @Test
    @Order(11)
    void createMemoryRefusesASettingOutsideTheApiLimits() {
        given().contentType("application/json")
                .body("""
                        {"name": "badNamespace", "eventExpiryDuration": 30, "namespaceKeys": [{"key": "actorId"}]}""")
                .when().post("/memories/create")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("namespaceKeys[0].key"));
    }

    // Catches: a memory kept with a key AWS KMS can't create its grant on. AWS answers so for the disabled and the
    // asymmetric key.
    @Test
    @Order(12)
    void aMemoryIsCreatedOnlyUnderAnEnabledSymmetricKeyThatExists() {
        String disabled = createKey("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String pending = createKey("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        try (KmsClient kms = kms()) {
            kms.disableKey(disable -> disable.keyId(disabled));
            kms.scheduleKeyDeletion(schedule -> schedule.keyId(pending).pendingWindowInDays(7));
        }
        String missing = disabled.substring(0, disabled.lastIndexOf('/') + 1) + "00000000-0000-0000-0000-000000000000";
        for (String refused : List.of(disabled, pending, missing, createKey("ECC_NIST_P256", "SIGN_VERIFY"))) {
            createUnder(refused).then().statusCode(400)
                    .header("X-Amzn-Errortype", "ValidationException")
                    .body("message", equalTo("Validation failed during CreateMemory: Provided encryption key " + refused
                            + " is missing required kms:CreateGrant permission."));
        }
        given().contentType("application/json").body("{}").when().post("/memories/").then().statusCode(200)
                .body("memories.id", everyItem(not(startsWith("keyed-"))));

        try (KmsClient kms = kms()) {
            kms.enableKey(enable -> enable.keyId(disabled));
        }
        String created = createUnder(disabled).then().statusCode(202)
                .body("memory.encryptionKeyArn", equalTo(disabled)).extract().path("memory.id");
        given().when().delete("/memories/" + created + "/delete").then().statusCode(202);
    }

    private static Response createUnder(String encryptionKeyArn) {
        return given().contentType("application/json").body("""
                {"name": "keyed", "eventExpiryDuration": 7, "encryptionKeyArn": "%s"}""".formatted(encryptionKeyArn))
                .when().post("/memories/create");
    }

    private static String createKey(String keySpec, String keyUsage) {
        try (KmsClient kms = kms()) {
            return kms.createKey(create -> create.keySpec(keySpec).keyUsage(keyUsage)).keyMetadata().arn();
        }
    }

    private static KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), "000000000000", Region.US_EAST_1);
    }
}
