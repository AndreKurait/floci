package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisStream;
import io.floci.aws.services.kinesis.model.OnDemandSettings;
import io.floci.aws.services.kinesis.model.RecordDistributionStrategy;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalMatchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::Kinesis::Stream}, whose provision body doubles as its update path. */
class KinesisCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";

    private KinesisService kinesis;
    private KinesisCfnProvisioner provisioner;
    private CloudFormationTemplateEngine engine;

    @BeforeEach
    void setUp() {
        kinesis = mock(KinesisService.class);
        provisioner = new KinesisCfnProvisioner(kinesis);
        engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        when(kinesis.listTagsForStream(anyString(), anyString())).thenReturn(Map.of());
    }

    private static KinesisStream stream(String arn, int retentionHours) {
        KinesisStream s = new KinesisStream();
        s.setStreamArn(arn);
        s.setRetentionPeriodHours(retentionHours);
        return s;
    }

    private static KinesisStream encryptedStream(String keyId) {
        KinesisStream s = stream("arn", 24);
        s.setEncryptionType("KMS");
        s.setKeyId(keyId);
        return s;
    }

    private StackResource provision(String json, String priorPhysicalId) {
        return provision(json, priorPhysicalId, null);
    }

    private StackResource provision(String json, String priorPhysicalId, String priorJson) {
        StackResource r = new StackResource();
        r.setLogicalId("Stream");
        r.setResourceType("AWS::Kinesis::Stream");
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        provisioner.provision(r, props(json),
                new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId, event -> { },
                        priorJson == null ? null : props(priorJson)));
        return r;
    }

    @Test
    void createUsesTheExplicitNameAndExposesTheArn() {
        when(kinesis.createStream(eq("s"), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                eq(REGION)))
                .thenReturn(stream("arn:aws:kinesis:us-east-1:000000000000:stream/s", 24));

        StackResource r = provision("""
                {"Name": "s", "ShardCount": "3"}
                """, null);

        verify(kinesis).createStream("s", 3, null, null, Map.of(), null, null, null, OnDemandSettings.NONE, REGION);
        assertEquals("s", r.getPhysicalId(), "Ref is the stream name");
        // aws-kinesis-stream.json readOnlyProperties
        assertEquals(Map.of("Arn", "arn:aws:kinesis:us-east-1:000000000000:stream/s"), r.getAttributes());
    }

    @Test
    void shardCountDefaultsToOneWhenAbsentOrUnparseable() {
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));

        provision("""
                {"Name": "a"}
                """, null);
        verify(kinesis).createStream("a", 1, null, null, Map.of(), null, null, null, OnDemandSettings.NONE, REGION);

        provision("""
                {"Name": "b", "ShardCount": "many"}
                """, null);
        verify(kinesis).createStream("b", 1, null, null, Map.of(), null, null, null, OnDemandSettings.NONE, REGION);
    }

    @Test
    void streamModeDetailsAreForwarded() {
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s", "StreamModeDetails": {"StreamMode": "ON_DEMAND"}}
                """, null);

        verify(kinesis).createStream("s", 1, "ON_DEMAND", null, Map.of(), null, null, null,
                OnDemandSettings.NONE, REGION);
    }

    @Test
    void streamEncryptionIsAppliedOnCreate() {
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s", "StreamEncryption": {"EncryptionType": "KMS", "KeyId": "alias/aws/kinesis"}}
                """, null);

        verify(kinesis).createStream("s", 1, null, null, Map.of(), null, "KMS", "alias/aws/kinesis",
                OnDemandSettings.NONE, REGION);
    }

    @Test
    void theRecordSizeAndTheShardLevelMetricsAreAppliedOnCreate() {
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s", "MaxRecordSizeInKiB": 2048, "DesiredShardLevelMetrics": ["IncomingBytes"]}
                """, null);

        verify(kinesis).createStream("s", 1, null, 2048, Map.of(), null, null, null, OnDemandSettings.NONE, REGION);
        verify(kinesis).enableEnhancedMonitoring("s", List.of("IncomingBytes"), REGION);
    }

    @Test
    void aStreamWhoseMetricsAreRefusedIsDeletedAgain() {
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));
        when(kinesis.enableEnhancedMonitoring("s", List.of("Unknown"), REGION))
                .thenThrow(new AwsException("InvalidArgumentException", "Invalid ShardLevelMetric: Unknown", 400));

        assertThrows(AwsException.class, () -> provision("""
                {"Name": "s", "DesiredShardLevelMetrics": ["Unknown"]}
                """, null));

        verify(kinesis).deleteCreated(any(), eq(REGION));
    }

    @Test
    void anUpdateTurnsOffTheMetricsItDropsAndPutsTheRecordSizeBackToOneMebibyte() {
        KinesisStream stream = stream("arn", 24);
        stream.setMaxRecordSizeInKiB(2048);
        stream.setEnhancedMonitoringMetrics(new HashSet<>(Set.of("IncomingBytes", "OutgoingBytes", "IncomingRecords")));
        when(kinesis.describeStream("s", REGION)).thenReturn(stream);

        provision("""
                {"Name": "s", "DesiredShardLevelMetrics": ["OutgoingBytes"]}
                """, "s", """
                {"Name": "s", "MaxRecordSizeInKiB": 2048,
                 "DesiredShardLevelMetrics": ["IncomingBytes", "OutgoingBytes"]}
                """);

        verify(kinesis).updateMaxRecordSize("s", 1024, REGION);
        verify(kinesis).disableEnhancedMonitoring("s", List.of("IncomingBytes"), REGION);
        verify(kinesis, never()).enableEnhancedMonitoring(any(), any(), any());
    }

    @Test
    void aRecordSizeAndMetricsNoTemplateDeclaredStay() {
        KinesisStream stream = stream("arn", 24);
        stream.setMaxRecordSizeInKiB(2048);
        stream.setEnhancedMonitoringMetrics(new HashSet<>(Set.of("IncomingBytes")));
        when(kinesis.describeStream("s", REGION)).thenReturn(stream);

        provision("{\"Name\": \"s\"}", "s", "{\"Name\": \"s\"}");

        verify(kinesis, never()).updateMaxRecordSize(any(), anyInt(), any());
        verify(kinesis, never()).disableEnhancedMonitoring(any(), any(), any());
    }

    @Test
    void theRecordSizeIsSetWhileTheStreamIsProvisioned() {
        KinesisStream onDemand = stream("arn", 24);
        onDemand.setStreamMode("ON_DEMAND");
        when(kinesis.describeStream("s", REGION)).thenReturn(onDemand);

        provision("{\"Name\": \"s\", \"MaxRecordSizeInKiB\": 2048}", "s",
                "{\"Name\": \"s\", \"StreamModeDetails\": {\"StreamMode\": \"ON_DEMAND\"}}");

        InOrder order = inOrder(kinesis);
        order.verify(kinesis).updateStreamMode("s", "PROVISIONED", REGION);
        order.verify(kinesis).updateMaxRecordSize("s", 2048, REGION);
    }

    private static KinesisStream onDemandStream(RecordDistributionStrategy strategy, Integer warmThroughputMiBps) {
        KinesisStream s = stream("arn", 24);
        s.setStreamMode("ON_DEMAND");
        s.setRecordDistributionStrategy(strategy);
        s.setWarmThroughputMiBps(warmThroughputMiBps);
        return s;
    }

    // Catches: a stack's on-demand stream that ignores its record distribution strategy and warm throughput.
    @Test
    void theOnDemandSettingsAreAppliedOnCreateAndTheWarmThroughputCanBeRead() {
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString())).thenReturn(onDemandStream(RecordDistributionStrategy.AUTO, 200));

        StackResource r = provision("""
                {"Name": "s", "StreamModeDetails": {"StreamMode": "ON_DEMAND"},
                 "RecordDistributionStrategy": "AUTO", "WarmThroughputMiBps": 200}
                """, null);

        verify(kinesis).createStream("s", 1, "ON_DEMAND", null, Map.of(), null, null, null,
                new OnDemandSettings(RecordDistributionStrategy.AUTO, 200), REGION);
        assertEquals("200", r.getAttributes().get("WarmThroughputObject.TargetMiBps"));
        assertEquals("200", r.getAttributes().get("WarmThroughputObject.CurrentMiBps"));
    }

    // Catches: the settings sent to a stream that is still provisioned, which Kinesis refuses.
    @Test
    void theOnDemandSettingsFollowTheChangeOfTheMode() {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s", "StreamModeDetails": {"StreamMode": "ON_DEMAND"},
                 "RecordDistributionStrategy": "AUTO", "WarmThroughputMiBps": 200}
                """, "s", "{\"Name\": \"s\"}");

        InOrder order = inOrder(kinesis);
        order.verify(kinesis).updateStreamMode("s", "ON_DEMAND", REGION);
        order.verify(kinesis).updateStreamRecordDistributionStrategy("s", RecordDistributionStrategy.AUTO, REGION);
        order.verify(kinesis).updateStreamWarmThroughput("s", 200, REGION);
    }

    // Catches: a dropped strategy that stays AUTO, and a dropped warm throughput that is taken away.
    @Test
    void aDroppedStrategyGoesBackToTheDefaultAndADroppedWarmThroughputStays() {
        when(kinesis.describeStream("s", REGION)).thenReturn(onDemandStream(RecordDistributionStrategy.AUTO, 200));

        StackResource r = provision("""
                {"Name": "s", "StreamModeDetails": {"StreamMode": "ON_DEMAND"}}
                """, "s", """
                {"Name": "s", "StreamModeDetails": {"StreamMode": "ON_DEMAND"},
                 "RecordDistributionStrategy": "AUTO", "WarmThroughputMiBps": 200}
                """);

        verify(kinesis).updateStreamRecordDistributionStrategy("s", RecordDistributionStrategy.USER_PARTITION_KEY,
                REGION);
        verify(kinesis, never()).updateStreamWarmThroughput(any(), anyInt(), any());
        assertEquals("200", r.getAttributes().get("WarmThroughputObject.TargetMiBps"));
    }

    // Catches: a strategy or warm throughput set outside the stack that an update of something else resets.
    @Test
    void onDemandSettingsNoTemplateDeclaredStay() {
        when(kinesis.describeStream("s", REGION)).thenReturn(onDemandStream(RecordDistributionStrategy.AUTO, 200));
        String template = "{\"Name\": \"s\", \"StreamModeDetails\": {\"StreamMode\": \"ON_DEMAND\"}}";

        provision(template, "s", template);

        verify(kinesis, never()).updateStreamRecordDistributionStrategy(any(), any(), any());
        verify(kinesis, never()).updateStreamWarmThroughput(any(), anyInt(), any());
    }

    // Catches: an update that changes the retention first and only then finds the strategy cannot be had.
    @Test
    void anOnDemandSettingOfAProvisionedStreamIsRefusedBeforeAnythingChanges() {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 24));

        for (String setting : List.of("\"RecordDistributionStrategy\": \"AUTO\"", "\"WarmThroughputMiBps\": 1")) {
            assertThrows(AwsException.class, () -> provision(
                    "{\"Name\": \"s\", \"RetentionPeriodHours\": 48, " + setting + "}", "s", "{\"Name\": \"s\"}"));
        }
        verify(kinesis, never()).increaseStreamRetentionPeriod(any(), anyInt(), any());
    }

    @Test
    void anUnknownStrategyFailsTheModelValidation() {
        AwsException refused = assertThrows(AwsException.class, () -> provision("""
                {"Name": "s", "StreamModeDetails": {"StreamMode": "ON_DEMAND"}, "RecordDistributionStrategy": "RANDOM"}
                """, null));

        assertEquals("Model validation failed (#/RecordDistributionStrategy: failed validation constraint for"
                + " keyword [enum])", refused.getMessage());
    }

    @Test
    void addingStreamEncryptionOnUpdateStartsIt() {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s", "StreamEncryption": {"EncryptionType": "KMS", "KeyId": "alias/aws/kinesis"}}
                """, "s");

        verify(kinesis).startStreamEncryption("s", "KMS", "alias/aws/kinesis", REGION);
        verify(kinesis, never()).stopStreamEncryption(anyString(), anyString());
    }

    @Test
    void changingTheStreamEncryptionKeyOnUpdateStartsItWithTheNewKey() {
        when(kinesis.describeStream("s", REGION)).thenReturn(encryptedStream("alias/old"));

        provision("""
                {"Name": "s", "StreamEncryption": {"EncryptionType": "KMS", "KeyId": "alias/new"}}
                """, "s");

        verify(kinesis).startStreamEncryption("s", "KMS", "alias/new", REGION);
    }

    @Test
    void unchangedStreamEncryptionIsLeftAlone() {
        when(kinesis.describeStream("s", REGION)).thenReturn(encryptedStream("alias/aws/kinesis"));

        provision("""
                {"Name": "s", "StreamEncryption": {"EncryptionType": "KMS", "KeyId": "alias/aws/kinesis"}}
                """, "s");

        verify(kinesis, never()).startStreamEncryption(anyString(), anyString(), anyString(), anyString());
        verify(kinesis, never()).stopStreamEncryption(anyString(), anyString());
    }

    /** "Removing this property from your stack template and updating your stack disables encryption." */
    @Test
    void removingStreamEncryptionOnUpdateStopsIt() {
        when(kinesis.describeStream("s", REGION)).thenReturn(encryptedStream("alias/aws/kinesis"));

        provision("""
                {"Name": "s"}
                """, "s");

        verify(kinesis).stopStreamEncryption("s", REGION);
    }

    /**
     * provision() re-runs on every UpdateStack, so an unchanged name must reconcile rather than
     * call createStream again, which the service rejects with ResourceInUseException.
     */
    @Test
    void anUnchangedNameReconcilesInsteadOfRecreating() {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s"}
                """, "s");

        verify(kinesis, never()).createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString());
        verify(kinesis, never()).updateStreamMode("s", "PROVISIONED", REGION);
    }

    @Test
    void retentionMovesInTheRightDirectionOnly() {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s", "RetentionPeriodHours": "48"}
                """, "s");
        verify(kinesis).increaseStreamRetentionPeriod("s", 48, REGION);

        provision("""
                {"Name": "s", "RetentionPeriodHours": "12"}
                """, "s");
        verify(kinesis).decreaseStreamRetentionPeriod(eq("s"), eq(12), any(), eq(REGION));

        provision("""
                {"Name": "s", "RetentionPeriodHours": "24"}
                """, "s");
        verify(kinesis, never()).increaseStreamRetentionPeriod("s", 24, REGION);
        verify(kinesis, never()).decreaseStreamRetentionPeriod(anyString(), eq(24), any(), anyString());
    }

    @Test
    void aRetentionPeriodTheUpdateDropsGoesBackToADayAndOneNeverDeclaredStays() {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 48));

        provision("""
                {"Name": "s"}
                """, "s", """
                {"Name": "s"}
                """);
        verify(kinesis, never()).decreaseStreamRetentionPeriod(anyString(), anyInt(), any(), anyString());

        provision("""
                {"Name": "s"}
                """, "s", """
                {"Name": "s", "RetentionPeriodHours": 48}
                """);
        verify(kinesis).decreaseStreamRetentionPeriod(eq("s"), eq(24), any(), eq(REGION));
    }

    @Test
    void reconcileRemovesTagsDroppedFromTheTemplate() {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 24));
        when(kinesis.listTagsForStream("s", REGION)).thenReturn(Map.of("stale", "1", "kept", "2"));

        provision("""
                {"Name": "s", "Tags": [{"Key": "kept", "Value": "2"}]}
                """, "s", """
                {"Name": "s", "Tags": [{"Key": "stale", "Value": "1"}]}
                """);

        verify(kinesis).removeTagsFromStream("s", List.of("stale"), REGION);
        verify(kinesis, never()).addTagsToStream(any(), any(), any());
    }

    @Test
    void reconcileAllowsReplacingOneTagAtTheFiftyTagLimit() throws Exception {
        when(kinesis.describeStream("s", REGION)).thenReturn(stream("arn", 24));
        Map<String, String> existingTags = new LinkedHashMap<>();
        Map<String, String> desiredTags = new LinkedHashMap<>();
        for (int i = 0; i < 50; i++) {
            existingTags.put("tag-" + i, "old");
            if (i < 49) {
                desiredTags.put("tag-" + i, "old");
            }
        }
        desiredTags.put("tag-new", "new");
        when(kinesis.listTagsForStream("s", REGION)).thenReturn(existingTags);
        List<Map<String, String>> desiredTagEntries = desiredTags.entrySet().stream()
                .map(entry -> Map.of("Key", entry.getKey(), "Value", entry.getValue()))
                .toList();
        String body = MAPPER.writeValueAsString(Map.of("Name", "s", "Tags", desiredTagEntries));

        provision(body, "s", """
                {"Name": "s", "Tags": [{"Key": "tag-49", "Value": "old"}]}
                """);

        verify(kinesis).removeTagsFromStream("s", List.of("tag-49"), REGION);
        verify(kinesis).addTagsToStream("s", Map.of("tag-new", "new"), REGION);
    }

    /** A stream deleted out of band since the last update falls back to a fresh create. */
    @Test
    void aMissingStreamFallsBackToCreate() {
        when(kinesis.describeStream("s", REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "gone", 400));
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));

        provision("""
                {"Name": "s"}
                """, "s");

        verify(kinesis).createStream("s", 1, null, null, Map.of(), null, null, null, OnDemandSettings.NONE, REGION);
    }

    @Test
    void aRenameCreatesTheNewStreamAndDefersDeletionToCleanupInTheStackRegion() {
        when(kinesis.describeStream("old", REGION)).thenReturn(stream("arn-old", 24));
        when(kinesis.createStream(eq("new"), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));

        StackResource r = provision("""
                {"Name": "new"}
                """, "old");

        assertEquals("new", r.getPhysicalId());
        verify(kinesis, never()).deleteStream(eq("old"), any());

        assertTrue(provisioner.completeUpdate(r).complete());
        verify(kinesis).deleteStream("old", REGION);
        verify(kinesis, never()).deleteStream(eq("old"), not(eq(REGION)));
    }

    @Test
    void anUnnamedStreamGetsAGeneratedNameKeptAcrossUpdates() {
        when(kinesis.createStream(anyString(), anyInt(), any(), any(), anyMap(), any(), any(), any(), any(),
                anyString()))
                .thenReturn(stream("arn", 24));

        StackResource created = provision("{}", null);
        assertTrue(created.getPhysicalId().startsWith("my-stack-Stream-"), created.getPhysicalId());

        when(kinesis.describeStream(created.getPhysicalId(), REGION)).thenReturn(stream("arn", 24));
        StackResource updated = provision("{}", created.getPhysicalId());
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
    }

    /** The stream is read once its settings are changed, and an update that fails there is undone like any other. */
    @Test
    void anUpdateWhoseStreamCannotBeReadAfterwardsIsUndone() throws Exception {
        KinesisService streams = spy(new KinesisService(new InMemoryStorageFactory("000000000000"),
                new RegionResolver(REGION, "000000000000")));
        CloudFormationService stacks = CloudFormationServiceFixture.create(new KinesisCfnProvisioner(streams));
        deploy(stacks, "CREATE", 24);
        List<Integer> read = new ArrayList<>();
        doAnswer(call -> {
            KinesisStream stream = (KinesisStream) call.callRealMethod();
            read.add(stream.getRetentionPeriodHours());
            if (stream.getRetentionPeriodHours() == 48) {
                throw new AwsException("InternalFailure", "The stream cannot be read", 500);
            }
            return stream;
        }).when(streams).describeStream("s", REGION);

        deploy(stacks, "UPDATE", 48);

        assertTrue(read.contains(48), "the update changed the stream");
        assertEquals("UPDATE_ROLLBACK_COMPLETE",
                stacks.describeStacks("stack", REGION, "000000000000").getFirst().getStatus());
        assertEquals(24, streams.describeStream("s", REGION).getRetentionPeriodHours());
    }

    private static void deploy(CloudFormationService stacks, String kind, int retentionHours) throws Exception {
        stacks.createChangeSet("stack", kind, kind, """
                {"Resources": {"Stream": {"Type": "AWS::Kinesis::Stream",
                  "Properties": {"Name": "s", "ShardCount": 1, "RetentionPeriodHours": %d}}}}
                """.formatted(retentionHours), null, Map.of(), List.of(), Map.of(), REGION);
        stacks.executeChangeSetWithToken("stack", kind, REGION, false, null).get(30, TimeUnit.SECONDS);
    }

    @Test
    void deleteReachesTheService() {
        provisioner.delete("AWS::Kinesis::Stream", "s", REGION);
        verify(kinesis).deleteStream("s", REGION);
    }
}
