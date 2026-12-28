package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.ResourceToImport;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackUpdateSnapshot;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the CloudFormation stack model graph survives a restart by round-tripping it through a
 * fresh {@link PersistentStorage} instance (criteria #10, #11). Mirrors {@code RulePersistenceTest}.
 */
class CloudFormationStackPersistenceTest {

    @TempDir
    Path tempDir;

    private static final String KEY = "000000000000/my-stack:us-east-1";
    private static final String STACK_POLICY =
            "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"Update:*\",\"Principal\":\"*\",\"Resource\":\"*\"}]}";
    private static final String PENDING_POLICY =
            "{\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"Update:*\",\"Principal\":\"*\",\"Resource\":\"*\"}]}";

    @Test
    void pendingImportIdentifiersSurviveAStorageReload() {
        Path filePath = tempDir.resolve("pending-import.json");
        ResourceToImport rule = new ResourceToImport("AWS::EC2::SecurityGroupIngress", "Rule",
                Map.of("Id", "sgr-12345678"));
        ChangeSet changeSet = new ChangeSet();
        changeSet.setChangeSetName("adopt");
        changeSet.setChangeSetType("IMPORT");
        changeSet.setStatus("CREATE_COMPLETE");
        changeSet.setExecutionStatus("AVAILABLE");
        changeSet.setResourcesToImport(List.of(rule));
        changeSet.setImportPhysicalIds(Map.of("Rule", "sgr-12345678"));
        Stack stack = new Stack();
        stack.setStackName("my-stack");
        stack.setStatus("REVIEW_IN_PROGRESS");
        stack.getChangeSets().put("adopt", changeSet);
        PersistentStorage<String, Stack> writer = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        writer.put(KEY, stack);

        PersistentStorage<String, Stack> reader = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        reader.load();
        ChangeSet restored = reader.get(KEY).orElseThrow().getChangeSets().get("adopt");
        assertEquals("IMPORT", restored.getChangeSetType());
        assertEquals("AVAILABLE", restored.getExecutionStatus());
        assertEquals(List.of(rule), restored.getResourcesToImport());
        assertEquals(Map.of("Rule", "sgr-12345678"), restored.getImportPhysicalIds());
    }

    @Test
    void stackGraphPersistsAcrossInstances() {
        Path filePath = tempDir.resolve("cloudformation-stacks.json");

        Stack stack = new Stack();
        stack.setStackId("arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/abc123");
        stack.setStackName("my-stack");
        stack.setRegion("us-east-1");
        stack.setStatus("CREATE_COMPLETE");
        stack.setRoleArn("arn:aws:iam::000000000000:role/deployment/active");
        stack.setDisableRollback(true);
        stack.setDeleteOnCreateFailure(true);
        stack.setTemplateBody("{\"Resources\":{}}");
        stack.setLastStableState(new StackUpdateSnapshot("{}", "{ }", Map.of("Env", "dev"), Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), Map.of("stage", "one"), null, null, null,
                Map.of("{{resolve:ssm:/app/zone}}", "first")).storedByTheFailedUpdate().withAttemptedResources("{}"));
        stack.replaceSsmReferenceValues(Map.of("{{resolve:ssm:/app/zone}}", "second"));
        stack.setDeployedTemplateBody("{\"Resources\":{\"MyBucket\":{}}}");
        stack.getParameters().put("Env", "prod");
        stack.getOutputs().put("BucketArn", "arn:aws:s3:::my-bucket");
        stack.getExports().put("MyExport", "exported-value");
        stack.getTags().put("team", "platform");
        stack.setStackPolicyBody(STACK_POLICY);

        StackResource resource = new StackResource();
        resource.setLogicalId("MyBucket");
        resource.setPhysicalId("my-bucket");
        resource.setResourceType("AWS::S3::Bucket");
        resource.setStatus("CREATE_COMPLETE");
        resource.getAttributes().put("Arn", "arn:aws:s3:::my-bucket");
        stack.getResources().put("MyBucket", resource);

        StackEvent event = new StackEvent();
        event.setStackName("my-stack");
        event.setLogicalResourceId("MyBucket");
        event.setResourceStatus("CREATE_COMPLETE");
        stack.getEvents().add(event);

        ChangeSet changeSet = new ChangeSet();
        changeSet.setChangeSetName("initial-create");
        changeSet.setStackName("my-stack");
        changeSet.setStatus("CREATE_COMPLETE");
        String original = """
                {"Resources":{"Resource":{"Fn::Transform":{"Name":"AWS::Include",
                  "Parameters":{"Location":"s3://template-snippets/resource.json"}}}}}
                """;
        String processed = """
                {"Resources":{"Resource":{"Type":"AWS::SSM::Parameter",
                  "Properties":{"Type":"String","Value":"approved"}}}}
                """;
        changeSet.setTemplateBody(original);
        changeSet.setProcessedTemplateBody(processed);
        changeSet.setRoleArn("arn:aws:iam::000000000000:role/deployment/proposed");
        changeSet.setStackPolicyBody(PENDING_POLICY);
        changeSet.setIncludedTemplateBody("snapshot before SAM expansion");
        stack.getChangeSets().put("initial-create", changeSet);
        ChangeSet captured = new ChangeSet();
        captured.setChangeSetName("captured-include");
        captured.setStatus("CREATE_COMPLETE");
        captured.setStackPolicyBody(PENDING_POLICY);
        captured.setTemplateBody("submitted template");
        captured.setIncludedTemplateBody("template with the S3 snippet");
        stack.getChangeSets().put("captured-include", captured);

        PersistentStorage<String, Stack> writer = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        writer.put(KEY, stack);

        // Fresh instance + load() simulates a Floci restart reading the same file
        PersistentStorage<String, Stack> reader = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        reader.load();

        Optional<Stack> loadedOpt = reader.get(KEY);
        assertTrue(loadedOpt.isPresent(), "Stack should survive a fresh PersistentStorage + load()");
        Stack loaded = loadedOpt.get();

        assertEquals("my-stack", loaded.getStackName());
        assertEquals("us-east-1", loaded.getRegion());
        assertEquals("CREATE_COMPLETE", loaded.getStatus());
        assertEquals("arn:aws:iam::000000000000:role/deployment/active", loaded.getRoleArn());
        assertTrue(loaded.isDisableRollback());
        assertTrue(loaded.isDeleteOnCreateFailure());
        assertEquals("{\"Resources\":{\"MyBucket\":{}}}", loaded.getDeployedTemplateBody());
        assertEquals("{ }", loaded.getLastStableState().originalTemplateBody());
        assertEquals(Map.of("{{resolve:ssm:/app/zone}}", "second"), loaded.ssmReferenceValuesSnapshot());
        assertEquals(Map.of("{{resolve:ssm:/app/zone}}", "first"), loaded.getLastStableState().ssmReferenceValues());
        assertEquals(Map.of("stage", "one"), loaded.getLastStableState().tags());
        assertEquals("arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/abc123", loaded.getStackId());
        assertNotNull(loaded.getCreationTime(), "Instant fields must round-trip");
        assertEquals("prod", loaded.getParameters().get("Env"));
        assertEquals("arn:aws:s3:::my-bucket", loaded.getOutputs().get("BucketArn"));
        assertEquals("exported-value", loaded.getExports().get("MyExport"));
        assertEquals("platform", loaded.getTags().get("team"));
        assertEquals(STACK_POLICY, loaded.getStackPolicyBody());

        StackResource loadedResource = loaded.getResources().get("MyBucket");
        assertNotNull(loadedResource, "Nested stack resources must round-trip");
        assertEquals("my-bucket", loadedResource.getPhysicalId());
        assertEquals("AWS::S3::Bucket", loadedResource.getResourceType());
        assertEquals("CREATE_COMPLETE", loadedResource.getStatus());
        assertEquals("arn:aws:s3:::my-bucket", loadedResource.getAttributes().get("Arn"));

        assertEquals(1, loaded.getEvents().size());
        assertEquals("CREATE_COMPLETE", loaded.getEvents().get(0).getResourceStatus());
        assertTrue(loaded.getChangeSets().containsKey("initial-create"));
        assertEquals("CREATE_COMPLETE", loaded.getChangeSets().get("initial-create").getStatus());
        assertEquals("arn:aws:iam::000000000000:role/deployment/proposed",
                loaded.getChangeSets().get("initial-create").getRoleArn());
        assertEquals(PENDING_POLICY, loaded.getChangeSets().get("initial-create").getStackPolicyBody());
        assertEquals(original, loaded.getChangeSets().get("initial-create").getTemplateBody());
        assertEquals(processed, loaded.getChangeSets().get("initial-create").getProcessedTemplateBody());
        assertEquals("snapshot before SAM expansion",
                loaded.getChangeSets().get("initial-create").getIncludedTemplateBody());
        ChangeSet pending = loaded.getChangeSets().get("captured-include");
        assertNotNull(pending);
        assertEquals("CREATE_COMPLETE", pending.getStatus());
        assertEquals(PENDING_POLICY, pending.getStackPolicyBody());
        assertEquals("submitted template", pending.getTemplateBody());
        assertEquals("template with the S3 snippet", pending.templateForExecution());

    }

    @Test
    void historicalEventTokensSurviveLaterOperationsAndStorageReloads() {
        Path filePath = tempDir.resolve("event-tokens.json");
        Stack stack = new Stack();
        stack.setStackName("my-stack");
        stack.setClientRequestToken("Create-Aa-123");
        StackEvent created = new StackEvent();
        created.setResourceStatus("CREATE_COMPLETE");
        created.setClientRequestToken("Create-Aa-123");
        stack.getEvents().add(created);

        PersistentStorage<String, Stack> writer = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        writer.put(KEY, stack);
        PersistentStorage<String, Stack> updater = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        updater.load();
        Stack restored = updater.get(KEY).orElseThrow();
        assertNull(restored.getClientRequestToken(), "The active operation token remains transient");
        assertEquals("Create-Aa-123", restored.getEvents().getFirst().getClientRequestToken());
        assertEquals(created.getEventId(), restored.getEvents().getFirst().getEventId());
        assertEquals(created.getTimestamp(), restored.getEvents().getFirst().getTimestamp());

        restored.setClientRequestToken("Update-Bb-456");
        StackEvent updated = new StackEvent();
        updated.setResourceStatus("UPDATE_COMPLETE");
        updated.setClientRequestToken("Update-Bb-456");
        restored.getEvents().add(updated);
        updater.put(KEY, restored);
        restored.setClientRequestToken("Delete-Cc-789");

        PersistentStorage<String, Stack> reader = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        reader.load();
        Stack loaded = reader.get(KEY).orElseThrow();
        assertNull(loaded.getClientRequestToken());
        assertEquals(List.of("Create-Aa-123", "Update-Bb-456"),
                loaded.eventsSnapshot().stream().map(StackEvent::getClientRequestToken).toList());
        assertEquals(List.of(created.getEventId(), updated.getEventId()),
                loaded.eventsSnapshot().stream().map(StackEvent::getEventId).toList());
        assertEquals(List.of("CREATE_COMPLETE", "UPDATE_COMPLETE"),
                loaded.eventsSnapshot().stream().map(StackEvent::getResourceStatus).toList());
    }

    @Test
    void aStackStoredBeforeParameterValuesWereKeptHasNone() throws Exception {
        Path filePath = tempDir.resolve("no-kept-values.json");
        Files.writeString(filePath, """
                {"%s":{"stackName":"my-stack","templateBody":"{}","lastStableState":{"templateBody":"{}",
                  "parameters":{},"resolvedParameters":{},"outputs":{},"exports":{},"outputExportNames":{},
                  "resources":{},"tags":{}}}}
                """.formatted(KEY));
        PersistentStorage<String, Stack> storage = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});

        storage.load();

        Stack loaded = storage.get(KEY).orElseThrow();
        assertEquals(Map.of(), loaded.ssmReferenceValuesSnapshot());
        assertNull(loaded.getLastStableState().ssmReferenceValues());
    }

    @Test
    void legacyEventWithoutATokenRemainsAbsentAfterStorageReload() throws Exception {
        Path filePath = tempDir.resolve("legacy-event-token.json");
        Files.writeString(filePath, """
                {"%s":{"stackName":"my-stack","events":[
                  {"eventId":"legacy-event","resourceStatus":"CREATE_COMPLETE"}
                ]}}
                """.formatted(KEY));
        PersistentStorage<String, Stack> updater = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        updater.load();
        Stack restored = updater.get(KEY).orElseThrow();
        assertEquals(1, restored.eventsSnapshot().size());
        assertNull(restored.getEvents().getFirst().getClientRequestToken());
        restored.setClientRequestToken("Later-Operation");
        updater.put(KEY, restored);

        PersistentStorage<String, Stack> reader = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        reader.load();
        Stack loaded = reader.get(KEY).orElseThrow();
        assertEquals(1, loaded.eventsSnapshot().size());
        assertEquals("legacy-event", loaded.getEvents().getFirst().getEventId());
        assertEquals("CREATE_COMPLETE", loaded.getEvents().getFirst().getResourceStatus());
        assertNull(loaded.getEvents().getFirst().getClientRequestToken());
        assertNull(loaded.getClientRequestToken());
    }

    @Test
    void ignoresUnknownPropertiesOnLoad() throws Exception {
        // A persisted file may contain fields a newer/older Floci version does not recognize.
        // Loading must not fail (forward/backward compatibility).
        Path filePath = tempDir.resolve("cloudformation-stacks.json");
        String legacyJson = """
                {
                  "%s" : {
                    "stackName" : "legacy-stack",
                    "region" : "us-east-1",
                    "status" : "CREATE_COMPLETE",
                    "changeSets" : {
                      "preview" : {
                        "changeSetName" : "preview",
                        "templateBody" : "{\\\"Resources\\\":{}}"
                      },
                      "legacy-preview" : {"templateBody" : "legacy template"}
                    },
                    "fieldFromFutureVersion" : "whatever"
                  }
                }
                """.formatted(KEY);
        Files.writeString(filePath, legacyJson);

        PersistentStorage<String, Stack> store = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        store.load();

        Optional<Stack> loaded = store.get(KEY);
        assertTrue(loaded.isPresent(), "Stacks with unknown extra fields should still load");
        assertEquals("legacy template", loaded.get().getChangeSets().get("legacy-preview").templateForExecution());
        assertEquals("legacy-stack", loaded.get().getStackName());
        assertEquals("CREATE_COMPLETE", loaded.get().getStatus());
        assertFalse(loaded.get().isDisableRollback(), "Legacy records retain default creation rollback");
        assertNull(loaded.get().getRoleArn(), "Legacy stacks retain caller-based execution");
        ChangeSet legacyChangeSet = loaded.get().getChangeSets().get("preview");
        assertEquals("{\"Resources\":{}}", legacyChangeSet.getTemplateBody());
        assertNull(legacyChangeSet.getProcessedTemplateBody(),
                "An older change set must not invent a historical processed template");
    }
}
