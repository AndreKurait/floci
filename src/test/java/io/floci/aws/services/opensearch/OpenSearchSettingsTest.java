package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.opensearch.model.Domain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What Floci reads, keeps and reports of the settings that change nothing about a domain's container. */
class OpenSearchSettingsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String COGNITO = """
            {"CognitoOptions": {"Enabled": true, "UserPoolId": "us-east-1_abc",
             "RoleArn": "arn:aws:iam::000000000000:role/es",
             "IdentityPoolId": "us-east-1:00000000-0000-0000-0000-000000000000"}}""";
    private static final Instant NOW = Instant.ofEpochSecond(1798459200L);

    private static Map<String, JsonNode> settings(String request) {
        return OpenSearchSettings.of(MAPPER.readTree(request));
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    @Test
    void theMembersOfTheModelAreReadAndOthersLeftOut() {
        Map<String, JsonNode> read = settings("""
                {"DomainName": "logs", "UseCase": "VECTOR", "EngineMode": "OPTIMIZED",
                 "SnapshotOptions": {"AutomatedSnapshotStartHour": 3, "Other": 1},
                 "LogPublishingOptions": {"ES_APPLICATION_LOGS": {"Enabled": false}}, "CognitoOptions": null}""");

        assertEquals(Map.of("UseCase", json("\"VECTOR\""), "EngineMode", json("\"OPTIMIZED\""),
                "SnapshotOptions", json("{\"AutomatedSnapshotStartHour\": 3}"),
                "LogPublishingOptions", json("{\"ES_APPLICATION_LOGS\": {\"Enabled\": false}}")), read);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"UseCase\": \"OTHER\"}",
            "{\"UseCase\": 1}",
            "{\"EngineMode\": \"optimized\"}",
            "{\"DeploymentStrategyOptions\": {}}",
            "{\"DeploymentStrategyOptions\": {\"DeploymentStrategy\": \"Fast\"}}",
            "{\"SnapshotOptions\": {\"AutomatedSnapshotStartHour\": 24}}",
            "{\"SnapshotOptions\": {\"AutomatedSnapshotStartHour\": -1}}",
            "{\"SnapshotOptions\": {\"AutomatedSnapshotStartHour\": 1.5}}",
            "{\"SnapshotOptions\": 3}",
            "{\"LogPublishingOptions\": {\"OTHER_LOGS\": {\"Enabled\": false}}}",
            "{\"LogPublishingOptions\": {\"AUDIT_LOGS\": {\"Enabled\": \"true\"}}}",
            "{\"LogPublishingOptions\": []}",
            "{\"CognitoOptions\": {\"Enabled\": \"yes\"}}",
            "{\"CognitoOptions\": {\"RoleArn\": \"role\"}}",
            "{\"CognitoOptions\": {\"UserPoolId\": \"pool\"}}",
            "{\"CognitoOptions\": {\"IdentityPoolId\": \"pool\"}}",
            "{\"AIMLOptions\": {\"NaturalLanguageQueryGenerationOptions\": {\"DesiredState\": \"ON\"}}}",
            "{\"AIMLOptions\": {\"S3VectorsEngine\": true}}",
            "{\"AutomatedSnapshotPauseOptions\": {\"StartTime\": 1}}",
            "{\"AutomatedSnapshotPauseOptions\": {\"Enabled\": true, \"StartTime\": \"soon\"}}",
            "{\"AutomatedSnapshotPauseOptions\": {\"Enabled\": true, \"StartTime\": 0, \"EndTime\": 259201}}"})
    void aValueTheModelDoesNotHaveIsRefused(String request) {
        AwsException refused = assertThrows(AwsException.class, () -> settings(request));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void anUpdateKeepsTheMembersAndLogTypesItDoesNotName() {
        Map<String, JsonNode> current = settings("""
                {"UseCase": "SEARCH", "LogPublishingOptions": {
                   "INDEX_SLOW_LOGS": {"Enabled": true,
                     "CloudWatchLogsLogGroupArn": "arn:aws:logs:us-east-1:000000000000:log-group:a"},
                   "SEARCH_SLOW_LOGS": {"Enabled": false}}}""");

        Map<String, JsonNode> merged = OpenSearchSettings.merged(current, settings("""
                {"LogPublishingOptions": {"INDEX_SLOW_LOGS": {"Enabled": false}}, "SnapshotOptions": {}}"""), false);

        assertEquals(json("\"SEARCH\""), merged.get("UseCase"));
        assertEquals(json("""
                {"INDEX_SLOW_LOGS": {"Enabled": false,
                   "CloudWatchLogsLogGroupArn": "arn:aws:logs:us-east-1:000000000000:log-group:a"},
                 "SEARCH_SLOW_LOGS": {"Enabled": false}}"""), merged.get("LogPublishingOptions"));
        assertTrue(OpenSearchSettings.enabled(current.get("LogPublishingOptions").get("INDEX_SLOW_LOGS")));
    }

    /** A pause is one period: one without an end is not given the end of the pause before it. */
    @Test
    void aNewSnapshotPauseReplacesTheOneBefore() {
        Map<String, JsonNode> current = settings(
                "{\"AutomatedSnapshotPauseOptions\": {\"Enabled\": true, \"StartTime\": 0, \"EndTime\": 60}}");
        Map<String, JsonNode> given = settings(
                "{\"AutomatedSnapshotPauseOptions\": {\"Enabled\": true, \"StartTime\": \"1970-01-02T00:00:00Z\"}}");

        JsonNode pause = OpenSearchSettings.merged(current, given, false).get("AutomatedSnapshotPauseOptions");
        assertEquals(Set.of("Enabled", "StartTime"), Set.copyOf(pause.propertyNames()));
        assertEquals(86_400, pause.path("StartTime").asLong());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"LogPublishingOptions\": {\"AUDIT_LOGS\": {\"Enabled\": true}}}",
            "{\"CognitoOptions\": {\"Enabled\": true, \"UserPoolId\": \"us-east-1_abc\"}}"})
    void aSettingThatIsTurnedOnNeedsWhatItUses(String request) {
        AwsException refused = assertThrows(AwsException.class,
                () -> OpenSearchSettings.merged(Map.of(), settings(request), true));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void theEngineModeStaysAsTheDomainWasCreated() {
        Map<String, JsonNode> optimized = settings("{\"EngineMode\": \"OPTIMIZED\"}");
        Map<String, JsonNode> general = settings("{\"EngineMode\": \"GENERAL\"}");

        assertEquals(optimized, OpenSearchSettings.merged(Map.of(), optimized, true));
        assertEquals(optimized, OpenSearchSettings.merged(optimized, optimized, false));
        // A domain created without one has the general mode.
        assertEquals(general, OpenSearchSettings.merged(Map.of(), general, false));
        assertThrows(AwsException.class, () -> OpenSearchSettings.merged(Map.of(), optimized, false));
        assertThrows(AwsException.class, () -> OpenSearchSettings.merged(optimized, general, false));
    }

    @Test
    void theDocumentedDefaultsAreReported() {
        assertEquals(Map.of("CognitoOptions", json("{\"Enabled\": false}"),
                "SnapshotOptions", json("{\"AutomatedSnapshotStartHour\": 0}")),
                OpenSearchSettings.reported(new Domain(), NOW));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"Enabled\": false} | Disabled",
            "{\"Enabled\": true} | Active",
            "{\"Enabled\": true, \"StartTime\": 1798459201} | Scheduled",
            "{\"Enabled\": true, \"StartTime\": 1798459200, \"EndTime\": 1798459201} | Active",
            "{\"Enabled\": true, \"StartTime\": 1798455600, \"EndTime\": 1798459200} | Completed"})
    void aSnapshotPauseReportsWhereItStands(String pause, String state) {
        Domain domain = new Domain();
        domain.setSettings(settings("{\"AutomatedSnapshotPauseOptions\": " + pause + "}"));

        assertEquals(state, OpenSearchSettings.reported(domain, NOW).get("AutomatedSnapshotPauseOptions").get("State")
                .stringValue());
        assertFalse(domain.getSettings().get("AutomatedSnapshotPauseOptions").has("State"));
    }

    @Test
    void queryGenerationReportsTheStateItReached() {
        Domain domain = new Domain();
        domain.setSettings(settings(
                "{\"AIMLOptions\": {\"NaturalLanguageQueryGenerationOptions\": {\"DesiredState\": \"ENABLED\"}}}"));

        assertEquals(json("""
                {"NaturalLanguageQueryGenerationOptions": {"DesiredState": "ENABLED",
                   "CurrentState": "ENABLE_COMPLETE"}}"""),
                OpenSearchSettings.reported(domain, NOW).get("AIMLOptions"));
    }

    @Test
    void turningCognitoOrAuditLogsOnNeedsABlueGreenDeployment() {
        Map<String, JsonNode> cognito = settings(COGNITO);
        Map<String, JsonNode> otherPool = settings(COGNITO.replace("us-east-1_abc", "us-east-1_def"));
        Map<String, JsonNode> otherRole = settings(COGNITO.replace("role/es", "role/other"));
        Map<String, JsonNode> audit = settings("{\"LogPublishingOptions\": {\"AUDIT_LOGS\": {\"Enabled\": true}}}");
        Map<String, JsonNode> slow = settings("{\"LogPublishingOptions\": {\"INDEX_SLOW_LOGS\": {\"Enabled\": true}}}");

        assertTrue(OpenSearchSettings.needsBlueGreen(Map.of(), cognito));
        assertTrue(OpenSearchSettings.needsBlueGreen(cognito, otherPool));
        assertTrue(OpenSearchSettings.needsBlueGreen(cognito, Map.of()));
        assertTrue(OpenSearchSettings.needsBlueGreen(Map.of(), audit));
        assertFalse(OpenSearchSettings.needsBlueGreen(cognito, otherRole));
        assertFalse(OpenSearchSettings.needsBlueGreen(audit, Map.of()));
        assertFalse(OpenSearchSettings.needsBlueGreen(Map.of(), slow));
    }
}
