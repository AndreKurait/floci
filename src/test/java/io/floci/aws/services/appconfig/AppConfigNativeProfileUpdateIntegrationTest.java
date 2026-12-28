package io.floci.aws.services.appconfig;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationProfileResponse;
import software.amazon.awssdk.services.appconfig.model.ResourceNotFoundException;
import software.amazon.awssdk.services.appconfig.model.Validator;
import software.amazon.awssdk.services.appconfig.model.ValidatorType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
@Timeout(90)
class AppConfigNativeProfileUpdateIntegrationTest extends AppConfigOwnedApplicationFixture {
    AppConfigNativeProfileUpdateIntegrationTest() {
        super("profile-update-", "audit.appconfig.profile-updates.directory",
                "target/profile-updates-wire", true);
    }

    @BeforeEach
    void openOwnedClients(TestInfo testInfo) {
        caseName = testInfo.getTestMethod().orElseThrow().getName();
        openClientsIn(Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L)));
    }

    @Test
    void nativeMetadataPatchRetainsOmittedFieldsAndResourceIdentity() throws IOException {
        configureSchema(true);
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelatedState();
        String renamed = marker + "-renamed";
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).name(renamed)).sdkHttpResponse().statusCode());
        GetConfigurationProfileResponse after = getProfile();
        assertEquals(modeled(before.toBuilder().name(renamed).build()), modeled(after));
        assertEquals(wire.lastResponse("UpdateConfigurationProfile"), wire.lastResponse("GetConfigurationProfile"));
        assertEquals(unrelated, unrelatedState());
        assertEquals(renamed, profiles(application).stream().filter(item -> item.id().equals(profile))
                .findFirst().orElseThrow().name());
    }

    @Test
    void emptyDescriptionClearsOnlyTheDescription() throws IOException {
        configureSchema(true);
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelatedState();
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).description("")).sdkHttpResponse().statusCode());
        GetConfigurationProfileResponse after = getProfile();
        assertEquals(modeled(before.toBuilder().description((String) null).build()), modeled(after));
        ObjectNode updateJson = (ObjectNode) wire.lastResponse("UpdateConfigurationProfile");
        JsonNode getJson = wire.lastResponse("GetConfigurationProfile");
        assertEquals("", updateJson.path("Description").textValue());
        assertFalse(getJson.has("Description"));
        updateJson.remove("Description");
        assertEquals(updateJson, getJson);
        assertEquals(unrelated, unrelatedState());
    }

    @Test
    void replacementValidatorControlsFutureValidationWithoutReplacingActiveBytes() {
        configureSchema(true);
        assertEquals("COMPLETE", start("1").stateAsString());
        assertArrayEquals(LABELED, poll(newSession()).configuration().asByteArray());
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelatedState();
        Validator replacement = Validator.builder().type(ValidatorType.JSON_SCHEMA)
                .content("{\"type\":\"object\",\"required\":[\"release\"],"
                        + "\"properties\":{\"release\":{\"enum\":[2]}}}").build();
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).validators(replacement)).sdkHttpResponse().statusCode());
        assertEquals(modeled(before.toBuilder().validators(replacement).build()), modeled(getProfile()));
        assertEquals(unrelated, unrelatedState());
        Map<String, AwsResponse> accepted = snapshot();
        assertEquals(new Outcome(400, "BadRequestException"), attempt(() -> client.validateConfiguration(request ->
                request.applicationId(application).configurationProfileId(profile).configurationVersion("1"))));
        assertEquals(204, client.validateConfiguration(request -> request.applicationId(application)
                .configurationProfileId(profile).configurationVersion("2")).sdkHttpResponse().statusCode());
        assertArrayEquals(LABELED, poll(newSession()).configuration().asByteArray());
        assertEquals(accepted, snapshot());
    }

    @Test
    void anEmptyValidatorListRemovesThePriorValidationRequirement() {
        configureSchema(true);
        assertEquals(3, createVersion(profile, null, "not-json".getBytes(StandardCharsets.UTF_8)));
        assertEquals(new Outcome(400, "BadRequestException"), attempt(() -> client.validateConfiguration(request ->
                request.applicationId(application).configurationProfileId(profile).configurationVersion("3"))));
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelatedState();
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).validators(List.of())).sdkHttpResponse().statusCode());
        // As on AWS, a profile without validators is returned without the member.
        assertEquals(modeled(before.toBuilder().validators((Collection<Validator>) null).build()), modeled(getProfile()));
        assertEquals(unrelated, unrelatedState());
        Map<String, AwsResponse> accepted = snapshot();
        assertEquals(204, client.validateConfiguration(request -> request.applicationId(application)
                .configurationProfileId(profile).configurationVersion("3")).sdkHttpResponse().statusCode());
        assertEquals(accepted, snapshot());
    }

    @Test
    void invalidValidatorCountRefusesTheWholeMetadataPatch() {
        configureSchema(true);
        Map<String, AwsResponse> before = snapshot();
        Validator validator = Validator.builder().type(ValidatorType.JSON_SCHEMA).content(SCHEMA).build();
        Outcome outcome = attempt(() -> client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).name(marker + "-must-not-persist")
                .validators(validator, validator, validator)));
        assertAll(() -> assertEquals(new Outcome(400, "BadRequestException"), outcome),
                () -> assertEquals(before, snapshot()));
    }

    @Test
    void nativePatchResolvesApplicationAndProfileNamesToTheirStoredIds() {
        configureSchema(true);
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelatedState();
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(marker)
                .configurationProfileId(marker + "-primary").description(marker + "-updated"))
                .sdkHttpResponse().statusCode());
        assertEquals(modeled(before.toBuilder().description(marker + "-updated").build()), modeled(getProfile()));
        assertEquals(unrelated, unrelatedState());
    }

    @Test
    void missingProfileUpdateReturnsNotFoundWithoutChangingSiblingState() {
        configureSchema(true);
        String missing = "zzzzzzz";
        assertFalse(profiles(application).stream().anyMatch(item ->
                missing.equals(item.id()) || missing.equals(item.name())));
        Map<String, AwsResponse> before = snapshot();
        Outcome outcome = attempt(() -> client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(missing).description(marker + "-must-not-persist")));
        assertAll(() -> assertEquals(new Outcome(404, "ResourceNotFoundException"), outcome),
                () -> assertEquals(before, snapshot()));
    }
}
