package io.floci.aws.services.appconfig;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.services.appconfig.model.ConfigurationProfileSummary;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationProfileResponse;
import software.amazon.awssdk.services.appconfig.model.Validator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
@Timeout(90)
class AppConfigNativeProfileUpdateIntegrationTest extends AppConfigOwnedApplicationFixture {
    @BeforeEach
    void createVersionedApplication() {
        createVersionedApplication(true);
    }

    @Test
    void nativeMetadataPatchRetainsOmittedFieldsAndResourceIdentity() throws IOException {
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelated();
        String renamed = marker + "-renamed";
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).name(renamed)).sdkHttpResponse().statusCode());
        GetConfigurationProfileResponse after = getProfile();
        assertEquals(modeled(before.toBuilder().name(renamed).build()), modeled(after));
        assertEquals(wire.lastResponse("UpdateConfigurationProfile"), wire.lastResponse("GetConfigurationProfile"));
        assertEquals(unrelated, unrelated());
        assertEquals(renamed, profiles().stream().filter(item -> item.id().equals(profile))
                .findFirst().orElseThrow().name());
    }

    @Test
    void emptyDescriptionClearsOnlyTheDescription() throws IOException {
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelated();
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
        assertEquals(unrelated, unrelated());
    }

    @Test
    void replacementValidatorControlsFutureValidationWithoutReplacingActiveBytes() {
        assertEquals("COMPLETE", start("1").stateAsString());
        assertArrayEquals(LABELED, poll(newSession()).configuration().asByteArray());
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelated();
        Validator replacement = schemaValidator("{\"type\":\"object\",\"required\":[\"release\"],"
                + "\"properties\":{\"release\":{\"enum\":[2]}}}");
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).validators(replacement)).sdkHttpResponse().statusCode());
        assertEquals(modeled(before.toBuilder().validators(replacement).build()), modeled(getProfile()));
        assertEquals(unrelated, unrelated());
        Map<String, AwsResponse> accepted = snapshot();
        assertEquals(new Outcome(400, "BadRequestException"), validate("1"));
        assertEquals(new Outcome(204, null), validate("2"));
        assertArrayEquals(LABELED, poll(newSession()).configuration().asByteArray());
        assertEquals(accepted, snapshot());
    }

    @Test
    void anEmptyValidatorListRemovesThePriorValidationRequirement() {
        assertEquals(3, createVersion(profile, null, "not-json".getBytes(StandardCharsets.UTF_8)));
        assertEquals(new Outcome(400, "BadRequestException"), validate("3"));
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelated();
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).validators(List.of())).sdkHttpResponse().statusCode());
        // As on AWS, a profile without validators is returned without the member.
        assertEquals(modeled(before.toBuilder().validators((Collection<Validator>) null).build()), modeled(getProfile()));
        assertEquals(unrelated, unrelated());
        Map<String, AwsResponse> accepted = snapshot();
        assertEquals(new Outcome(204, null), validate("3"));
        assertEquals(accepted, snapshot());
    }

    @Test
    void invalidValidatorCountRefusesTheWholeMetadataPatch() {
        Map<String, AwsResponse> before = snapshot();
        Validator validator = schemaValidator(SCHEMA);
        Outcome outcome = attempt(() -> client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).name(marker + "-must-not-persist")
                .validators(validator, validator, validator)));
        assertAll(() -> assertEquals(new Outcome(400, "BadRequestException"), outcome),
                () -> assertEquals(before, snapshot()));
    }

    @Test
    void nativePatchResolvesApplicationAndProfileNamesToTheirStoredIds() {
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> unrelated = unrelated();
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(marker)
                .configurationProfileId(marker + "-primary").description(marker + "-updated"))
                .sdkHttpResponse().statusCode());
        assertEquals(modeled(before.toBuilder().description(marker + "-updated").build()), modeled(getProfile()));
        assertEquals(unrelated, unrelated());
    }

    @Test
    void missingProfileUpdateReturnsNotFoundWithoutChangingSiblingState() {
        String missing = "zzzzzzz";
        assertFalse(profiles().stream().anyMatch(item ->
                missing.equals(item.id()) || missing.equals(item.name())));
        Map<String, AwsResponse> before = snapshot();
        Outcome outcome = attempt(() -> client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(missing).description(marker + "-must-not-persist")));
        assertAll(() -> assertEquals(new Outcome(404, "ResourceNotFoundException"), outcome),
                () -> assertEquals(before, snapshot()));
    }

    /** Everything but the profile, which these cases change, and its line in the list. */
    private Map<String, AwsResponse> unrelated() {
        assertEquals(Set.of(profile, independent), profiles().stream().map(ConfigurationProfileSummary::id)
                .collect(Collectors.toSet()));
        return snapshotWithout("profile/" + profile, "profiles");
    }

    private List<ConfigurationProfileSummary> profiles() {
        return client.listConfigurationProfiles(request -> request.applicationId(application)).items();
    }
}
