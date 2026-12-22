package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.stepfunctions.StepFunctionsExecutionCloud.Outcome;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.sfn.model.CreateStateMachineResponse;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineForExecutionResponse;
import software.amazon.awssdk.services.sfn.model.UpdateStateMachineResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Independent SDK controls anchored to the saved AWS/current-native whole-response comparison.
 * The transport tape retains unknown JSON fields which the SDK model intentionally discards.
 */
@QuarkusTest
class StepFunctionsExecutionConfigContractIntegrationTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DEFINITION =
            "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"Result\":\"original\",\"End\":true}}}";
    private static final String ACCOUNT = "771661203001";
    private static final Outcome ABSENT = new Outcome(400, "ExecutionDoesNotExist");

    @TestHTTPResource
    URI endpoint;

    @Test
    void initialUnupdatedConfigurationOmitsRevisionId() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("initial-revision")) {
            CreateStateMachineResponse created = cloud.create();
            String execution = cloud.start(created.stateMachineArn());
            DescribeStateMachineForExecutionResponse described = cloud.describe(execution);
            JsonNode raw = cloud.raw();
            assertAll(
                    () -> assertNull(described.revisionId()),
                    () -> assertFalse(raw.has("revisionId"), raw.toPrettyString()),
                    () -> assertEquals(created.creationDate(), described.updateDate()));
        }
    }

    @Test
    void rawDefaultConfigurationMatchesTheWholeObservedAwsResponse() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("raw-default")) {
            CreateStateMachineResponse created = cloud.create();
            String execution = cloud.start(created.stateMachineArn());
            cloud.describe(execution);
            JsonNode actual = cloud.raw();
            ObjectNode expected = MAPPER.createObjectNode();
            expected.put("stateMachineArn", created.stateMachineArn());
            expected.put("name", cloud.name);
            expected.put("definition", DEFINITION);
            expected.put("roleArn", cloud.role);
            expected.set("updateDate", cloud.createRaw.get("creationDate"));
            expected.set("loggingConfiguration", MAPPER.readTree("""
                    {"__type":"com.amazonaws.swf.base.model#LoggingConfiguration",
                     "level":"OFF","includeExecutionData":false}
                    """));
            expected.set("tracingConfiguration", MAPPER.readTree("""
                    {"__type":"com.amazonaws.swf.base.model#TracingConfiguration","enabled":false}
                    """));
            expected.set("encryptionConfiguration", MAPPER.readTree("""
                    {"__type":"com.amazonaws.swf.base.model#EncryptionConfiguration","type":"AWS_OWNED_KEY"}
                    """));
            assertEquals(expected, actual);
        }
    }

    @Test
    void metadataOnlyChangesOnlyTheDefinitionInTheRawResponse() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("metadata")) {
            String execution = cloud.start(cloud.create().stateMachineArn());
            cloud.describe(execution);
            ObjectNode original = (ObjectNode) cloud.raw();
            cloud.sfn.describeStateMachineForExecution(request -> request
                    .executionArn(execution).includedData("ALL_DATA"));
            JsonNode allData = cloud.raw();
            DescribeStateMachineForExecutionResponse metadata = cloud.sfn.describeStateMachineForExecution(
                    request -> request.executionArn(execution).includedData("METADATA_ONLY"));
            JsonNode metadataRaw = cloud.raw();
            ObjectNode expectedMetadata = original.deepCopy().put("definition", "{}");
            assertAll(
                    () -> assertEquals(original, allData),
                    () -> assertEquals("{}", metadata.definition()),
                    () -> assertEquals(expectedMetadata, metadataRaw));
        }
    }

    @Test
    void originalWholeSnapshotSurvivesDefinitionAndRoleUpdates() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("snapshot")) {
            String machine = cloud.create().stateMachineArn();
            String execution = cloud.start(machine);
            cloud.describe(execution);
            JsonNode original = cloud.raw();
            cloud.sfn.updateStateMachine(request -> request.stateMachineArn(machine)
                    .definition(DEFINITION.replace("original", "updated")).roleArn(cloud.role + "-updated"));
            cloud.describe(execution);
            assertEquals(original, cloud.raw());
        }
    }

    @Test
    void updatedVersionUsesTheUpdateRevisionDateAndBaseArn() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("updated-version")) {
            String machine = cloud.create().stateMachineArn();
            String updatedDefinition = DEFINITION.replace("original", "updated");
            UpdateStateMachineResponse updated = cloud.sfn.updateStateMachine(request -> request
                    .stateMachineArn(machine).definition(updatedDefinition).publish(true));
            String execution = cloud.start(updated.stateMachineVersionArn());
            cloud.sfn.updateStateMachine(request -> request.stateMachineArn(machine)
                    .definition(DEFINITION.replace("original", "later")));
            DescribeStateMachineForExecutionResponse described = cloud.describe(execution);
            assertAll(
                    () -> assertEquals(machine, described.stateMachineArn()),
                    () -> assertEquals(updated.revisionId(), described.revisionId()),
                    () -> assertEquals(updated.updateDate(), described.updateDate()),
                    () -> assertEquals(updatedDefinition, described.definition()));
        }
    }

    @Test
    void laterVersionPublicationRetainsTheConfigurationUpdateDate() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("later-publication")) {
            String machine = cloud.create().stateMachineArn();
            UpdateStateMachineResponse updated = cloud.sfn.updateStateMachine(request -> request
                    .stateMachineArn(machine).definition(DEFINITION.replace("original", "updated")));
            await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(10))
                    .until(() -> System.currentTimeMillis() > updated.updateDate().toEpochMilli() + 25);
            String version = cloud.sfn.publishStateMachineVersion(request -> request
                    .stateMachineArn(machine).revisionId(updated.revisionId())).stateMachineVersionArn();
            String execution = cloud.start(version);
            DescribeStateMachineForExecutionResponse described = cloud.describe(execution);
            assertAll(
                    () -> assertEquals(updated.updateDate(), described.updateDate()),
                    () -> assertEquals(updated.revisionId(), described.revisionId()));
        }
    }

    @Test
    void describeExecutionRefusesCompletedExecutionAfterConfirmedMachineDeletion() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("deleted-execution")) {
            String machine = cloud.create().stateMachineArn();
            String execution = cloud.start(machine);
            cloud.completed(execution);
            cloud.deleteAndConfirm(machine);
            Outcome actual = cloud.observe("after-delete", () -> cloud.sfn.describeExecution(request ->
                    request.executionArn(execution)));
            assertEquals(ABSENT, actual);
        }
    }

    @Test
    void describeConfigurationRefusesCompletedExecutionAfterConfirmedMachineDeletion() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("deleted-config")) {
            String machine = cloud.create().stateMachineArn();
            String execution = cloud.start(machine);
            cloud.completed(execution);
            cloud.deleteAndConfirm(machine);
            Outcome actual = cloud.observe("after-delete", () -> cloud.describe(execution));
            assertEquals(ABSENT, actual);
        }
    }

    @Test
    void recreatedMachineDoesNotRestoreOldExecutionVisibility() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("recreated-execution")) {
            String machine = cloud.create().stateMachineArn();
            String oldExecution = cloud.start(machine);
            cloud.completed(oldExecution);
            cloud.deleteAndConfirm(machine);
            Outcome afterDelete = cloud.observe("old-after-delete", () -> cloud.sfn.describeExecution(request ->
                    request.executionArn(oldExecution)));
            String replacement = cloud.create().stateMachineArn();
            String newExecution = cloud.start(replacement);
            cloud.completed(newExecution);
            Outcome afterRecreate = cloud.observe("old-after-recreate", () -> cloud.sfn.describeExecution(request ->
                    request.executionArn(oldExecution)));
            Outcome replacementRead = cloud.observe("replacement-read", () -> cloud.sfn.describeExecution(request ->
                    request.executionArn(newExecution)));
            assertAll(
                    () -> assertEquals(machine, replacement),
                    () -> assertEquals(ABSENT, afterDelete),
                    () -> assertEquals(ABSENT, afterRecreate),
                    () -> assertEquals(new Outcome(200, ""), replacementRead));
        }
    }

    @Test
    void recreatedMachineDoesNotRestoreOldConfigurationVisibility() throws Exception {
        try (StepFunctionsExecutionCloud cloud = cloud("recreated-config")) {
            String machine = cloud.create().stateMachineArn();
            String oldExecution = cloud.start(machine);
            cloud.completed(oldExecution);
            cloud.deleteAndConfirm(machine);
            Outcome afterDelete = cloud.observe("old-after-delete", () -> cloud.describe(oldExecution));
            String replacement = cloud.create().stateMachineArn();
            String newExecution = cloud.start(replacement);
            cloud.completed(newExecution);
            Outcome afterRecreate = cloud.observe("old-after-recreate", () -> cloud.describe(oldExecution));
            Outcome replacementRead = cloud.observe("replacement-read", () -> cloud.describe(newExecution));
            assertAll(
                    () -> assertEquals(machine, replacement),
                    () -> assertEquals(ABSENT, afterDelete),
                    () -> assertEquals(ABSENT, afterRecreate),
                    () -> assertEquals(new Outcome(200, ""), replacementRead));
        }
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn"})
    void configurationBelongsToTheSignedAccountAndPartition(String region, String partition) throws Exception {
        try (StepFunctionsExecutionCloud owner = cloud(ACCOUNT, region, partition, "ownership");
             StepFunctionsExecutionCloud foreign = cloud("771661203002", region, partition, "foreign")) {
            String machine = owner.create().stateMachineArn();
            String execution = owner.start(machine);
            DescribeStateMachineForExecutionResponse described = owner.describe(execution);
            Outcome refused = foreign.observe("foreign-read", () -> foreign.describe(execution));
            assertAll(
                    () -> assertEquals(machine, described.stateMachineArn()),
                    () -> assertEquals(owner.role, described.roleArn()),
                    () -> assertEquals(ABSENT, refused));
        }
    }

    @Test
    void configurationRefusesAnExecutionFromAnotherSigningRegion() throws Exception {
        try (StepFunctionsExecutionCloud owner = cloud("region-owner");
             StepFunctionsExecutionCloud foreign = cloud(ACCOUNT, "us-west-2", "aws", "region-foreign")) {
            String execution = owner.start(owner.create().stateMachineArn());
            Outcome refused = foreign.observe("foreign-region-read", () -> foreign.describe(execution));
            assertEquals(new Outcome(400, "InvalidArn"), refused);
        }
    }

    private StepFunctionsExecutionCloud cloud(String label) {
        return cloud(ACCOUNT, "us-east-1", "aws", label);
    }

    private StepFunctionsExecutionCloud cloud(String account, String region, String partition, String label) {
        return new StepFunctionsExecutionCloud(endpoint, account, region, partition, label, "execution-contract-", DEFINITION,
                "sfn-execution-contract");
    }

}
