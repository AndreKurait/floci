package io.floci.aws.services.emrserverless;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.emrserverless.JobRunKeys.NamedKey;
import io.floci.aws.services.emrserverless.model.Application;
import io.floci.aws.services.emrserverless.model.StartJobRunRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The keys a job run names are those its logs and its workers' disks are encrypted with, and no others. */
class JobRunKeysTest {

    private static final String S3 = """
            {"monitoringConfiguration": {"s3MonitoringConfiguration":
             {"logUri": "s3://logs/", "encryptionKeyArn": "%s"}}}
            """;
    private static final String DISK = """
            {"diskEncryptionConfiguration": {"encryptionKeyArn": "%s", "encryptionContext": {"team": "%s"}}}
            """;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void theRunsOwnConfigurationSupersedesTheApplications() {
        NamedKey ofLogs = new NamedKey("s3MonitoringConfiguration", "app", Map.of());
        NamedKey ofDisks = new NamedKey("diskEncryptionConfiguration", "app", Map.of("team", "data"));

        assertEquals(List.of(ofLogs), named(S3.formatted("app"), "{}"));
        assertEquals(List.of(new NamedKey("s3MonitoringConfiguration", "run", Map.of())),
                named(S3.formatted("app"), S3.formatted("run")));
        assertEquals(List.of(ofDisks), named(DISK.formatted("app", "data"), "{}"));
        assertEquals(List.of(new NamedKey("diskEncryptionConfiguration", "run", Map.of("team", "web"))),
                named(DISK.formatted("app", "data"), DISK.formatted("run", "web")));
        assertEquals(List.of(), named(DISK.formatted("app", "data"), "{\"diskEncryptionConfiguration\": {}}"));
        assertEquals(List.of(new NamedKey("s3MonitoringConfiguration", "run", Map.of()), ofDisks),
                named(DISK.formatted("app", "data"), S3.formatted("run")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            s3MonitoringConfiguration                 | "logUri": "s3://logs/" | true
            s3MonitoringConfiguration                 | "other": 1             | false
            managedPersistenceMonitoringConfiguration | "other": 1             | true
            managedPersistenceMonitoringConfiguration | "enabled": false       | false
            cloudWatchLoggingConfiguration            | "enabled": true        | true
            cloudWatchLoggingConfiguration            | "enabled": false       | false
            """)
    void theKeyOfAPlaceNoLogsGoToIsNotNamed(String configuration, String member, boolean named) {
        String run = "{\"monitoringConfiguration\": {\"" + configuration + "\": {" + member
                + ", \"encryptionKeyArn\": \"key\"}}}";

        assertEquals(named ? List.of(new NamedKey(configuration, "key", Map.of())) : List.of(), named("{}", run));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "\"\"", "null", "{}"})
    void anEncryptionContextOfAnotherKindOfValueIsRefused(String value) {
        AwsException refused = assertThrows(AwsException.class, () -> named("{}", """
                {"diskEncryptionConfiguration": {"encryptionKeyArn": "key", "encryptionContext": {"team": %s}}}
                """.formatted(value)));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aSubmissionNamingNobodyTakesNoKey() {
        Application application = mapper.readValue("{}", Application.class);
        StartJobRunRequest run = request(S3.formatted("run"));

        assertThrows(IllegalStateException.class, () -> JobRunKeys.requireNone(application, run));
        assertDoesNotThrow(() -> JobRunKeys.requireNone(application, request("{}")));
        assertDoesNotThrow(() -> JobRunKeys.requireNone(application, null));
    }

    private List<NamedKey> named(String application, String overrides) {
        return JobRunKeys.named(mapper.readValue(application, Application.class), request(overrides));
    }

    private StartJobRunRequest request(String overrides) {
        return mapper.readValue("{\"configurationOverrides\": " + overrides + "}", StartJobRunRequest.class);
    }
}
