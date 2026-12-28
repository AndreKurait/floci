package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.Bucket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** The cleanup record's orphan handling in isolation: what a provisioner records and what the engine's merge carries. */
class ReplacementCleanupTest {

    private final S3Service s3 = mock(S3Service.class);
    private final CfnEntityIdentities identities =
            new CfnEntityIdentities(s3, null, null, null, null, null, null, null, null);

    private static StackResource resource(String physicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("Subnet");
        r.setResourceType("AWS::EC2::Subnet");
        r.setPhysicalId(physicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    @Test
    void anOrphanIsOwedADeleteAndLeavesTheRecordOnceDeleted() {
        StackResource r = resource("subnet-prior");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.recordOrphan(r, "subnet-replacement", "AWS::EC2::Subnet", "us-east-1");

        assertTrue(ReplacementCleanup.hasReplacement(r));
        assertEquals("subnet-replacement", ReplacementCleanup.cleanupPhysicalId(r));
        UpdateCleanupResult result = ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(type + ":" + id + ":" + region));
        assertEquals(List.of("AWS::EC2::Subnet:subnet-replacement:us-east-1"), deleted);
        assertTrue(result.complete());
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "AWS::KMS::Key, 11111111-2222-4333-8444-555555555555",
        "AWS::EC2::FlowLog, fl-0123456789abcdef0",
        "AWS::EC2::SecurityGroup, sg-0123456789abcdef0"
    })
    void committedUpdateDeletesTheOrphanFromAFailedUpdate(String type, String orphanId) {
        KmsService kms = mock(KmsService.class);
        FlowLogService flowLogs = mock(FlowLogService.class);
        Ec2Service ec2 = mock(Ec2Service.class);
        CfnResourceProvisioner provisioner = switch (type) {
            case "AWS::KMS::Key" -> new KmsCfnProvisioner(kms);
            case "AWS::EC2::FlowLog" -> new Ec2FlowLogCfnProvisioner(flowLogs, ec2,
                    CfnResourceAccesses.unchecked());
            case "AWS::EC2::SecurityGroup" -> new Ec2SecurityGroupCfnProvisioner(ec2);
            default -> throw new AssertionError(type);
        };
        StackResource restored = new StackResource();
        restored.setResourceType(type);
        restored.setPhysicalId("live-id");
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(restored));
        verifyNoInteractions(kms, flowLogs, ec2);

        StackResource attempted = new StackResource();
        attempted.setLogicalId("Resource");
        attempted.setResourceType(type);
        attempted.setPhysicalId(orphanId);
        String region = "eu-west-2";
        ProvisionContext ctx = new ProvisionContext(null, region, "000000000000", "stack", restored.getPhysicalId());
        assertThrows(IllegalStateException.class, () -> CfnRollback.guarded(attempted, ctx, true,
                () -> { throw new IllegalStateException("Replacement delete failed"); },
                () -> { },
                () -> { throw new IllegalStateException("Update failed"); }));
        ReplacementCleanup.mergeDisplaced(restored, attempted);

        assertEquals(new UpdateCleanupResult(true, true, orphanId, 0, null), provisioner.completeUpdate(restored),
                "Committed cleanup for " + type);
        switch (type) {
            case "AWS::KMS::Key" -> verify(kms).scheduleKeyDeletion(orphanId, 7, region);
            case "AWS::EC2::FlowLog" -> verify(flowLogs).deleteFlowLogs(region, List.of(orphanId));
            case "AWS::EC2::SecurityGroup" -> verify(ec2).deleteSecurityGroup(region, orphanId);
            default -> throw new AssertionError(type);
        }
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(restored));
        verifyNoMoreInteractions(kms, flowLogs, ec2);
    }

    // Catches: an entity of another type with the same name, which this resource never made, taken over as its own.
    @Test
    void onlyAnEntityOfItsOwnTypeIsTheResourcesToTakeBack() {
        StackResource r = bucket("orders");
        ReplacementCleanup.recordOrphan(r, "orders-2", r.getResourceType(), "us-east-1");
        assertFalse(ReplacementCleanup.owes(r, "orders-2"::equals), "nothing tells it from a later one");
        buckets(Map.of("orders-2", 1));
        ReplacementCleanup.keepIdentities(r, "000000000000", identities);

        assertTrue(ReplacementCleanup.owes(r, "orders-2"::equals));
        assertFalse(ReplacementCleanup.owes(r, "orders"::equals));
        r.setResourceType("AWS::DynamoDB::Table");
        assertFalse(ReplacementCleanup.owes(r, "orders-2"::equals));
    }

    // Catches: what somebody made under the name of an entity they removed, deleted by the stack that owed it.
    @Test
    void anEntityMadeAgainUnderItsNameIsLeftInPlace() {
        StackResource r = bucket("new");
        ReplacementCleanup.recordOrphan(r, "old", r.getResourceType(), "us-east-1");
        ReplacementCleanup.recordOrphan(r, "older", r.getResourceType(), "us-east-1");
        buckets(Map.of("old", 1, "older", 1));
        ReplacementCleanup.keepIdentities(r, "000000000000", identities);

        buckets(Map.of("old", 2, "older", 1));

        assertEquals(Map.of("old",
                "AWS::S3::Bucket old is no longer the one this stack created, so it is left in place"),
                ReplacementCleanup.leaveRemade(r, identities));
        assertFalse(ReplacementCleanup.owes(r, "old"::equals));
        assertTrue(ReplacementCleanup.owes(r, "older"::equals));
        List<String> deleted = new ArrayList<>();
        assertTrue(ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id)).complete());
        assertEquals(List.of("older"), deleted);
    }

    @Test
    void anEntityThatCannotBeReadIsNeitherDeletedNorTakenBack() {
        StackResource r = bucket("new");
        ReplacementCleanup.recordOrphan(r, "old", r.getResourceType(), "us-east-1");
        buckets(Map.of("old", 1));
        ReplacementCleanup.keepIdentities(r, "000000000000", identities);
        when(s3.listBuckets()).thenThrow(new IllegalStateException("store unavailable"));

        assertEquals(Map.of(), ReplacementCleanup.leaveRemade(r, identities));

        assertFalse(ReplacementCleanup.owes(r, "old"::equals));
        UpdateCleanupResult result = ReplacementCleanup.complete(r, (type, id, region) -> fail("deleted " + id));
        assertFalse(result.complete());
        assertEquals(3, result.attempts());
        assertTrue(result.failureReason().contains("could not be read"), result.failureReason());
    }

    /** The owed bucket is gone, and an update of the resource makes one of that name: the stack's own again. */
    @Test
    void aReplacementUnderTheIdOfAnEntityThatIsGoneIsTheResourcesOwn() {
        StackResource r = bucket("new");
        ReplacementCleanup.recordOrphan(r, "old", r.getResourceType(), "us-east-1");
        buckets(Map.of("new", 1, "old", 1));
        ReplacementCleanup.keepIdentities(r, "000000000000", identities);
        buckets(Map.of("new", 1, "old", 2));
        r.setPhysicalId("old");
        ReplacementCleanup.record(r, update("new"), Map.of());
        ReplacementCleanup.keepIdentities(r, "000000000000", identities);

        assertEquals(Optional.empty(), ReplacementCleanup.remade(r, "old", identities));
        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("BucketNotEmpty");
        }));

        assertEquals("new", r.getPhysicalId());
        assertEquals(Map.of(), ReplacementCleanup.leaveRemade(r, identities));
        buckets(Map.of("new", 1, "old", 3));
        assertTrue(ReplacementCleanup.remade(r, "old", identities).isPresent());
    }

    @Test
    void mergingTakesWhatTellsTheEntityTheAttemptLeft() {
        StackResource previous = bucket("new");
        ReplacementCleanup.recordOrphan(previous, "old", previous.getResourceType(), "us-east-1");
        buckets(Map.of("old", 1));
        ReplacementCleanup.keepIdentities(previous, "000000000000", identities);
        StackResource attempted = bucket("new");
        ReplacementCleanup.recordOrphan(attempted, "old", attempted.getResourceType(), "us-east-1");
        buckets(Map.of("old", 2));
        ReplacementCleanup.keepIdentities(attempted, "000000000000", identities);

        ReplacementCleanup.mergeDisplaced(previous, attempted);

        assertEquals(Map.of(), ReplacementCleanup.leaveRemade(previous, identities));
        assertEquals("old", ReplacementCleanup.cleanupPhysicalId(previous));
    }

    private static StackResource bucket(String name) {
        StackResource r = resource(name);
        r.setResourceType("AWS::S3::Bucket");
        return r;
    }

    /** The buckets there are, each with the second it was made at. */
    private void buckets(Map<String, Integer> created) {
        when(s3.listBuckets()).thenReturn(created.entrySet().stream().map(entry -> {
            Bucket bucket = new Bucket(entry.getKey());
            bucket.setCreationDate(Instant.EPOCH.plusSeconds(entry.getValue()));
            return bucket;
        }).toList());
    }

    @Test
    void anOrphanIsNeverRetained() {
        StackResource r = resource("subnet-prior");
        r.setUpdateReplacePolicy("Retain");

        ReplacementCleanup.recordOrphan(r, "subnet-replacement", "AWS::EC2::Subnet", "us-east-1");

        assertEquals("subnet-replacement", ReplacementCleanup.cleanupPhysicalId(r), "Retain keeps what a committed replacement displaced, not a failed update's leftovers");
    }

    @Test
    void aDispatcherStubIsNeverOwedADelete() {
        StackResource r = resource("subnet-replacement");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));

        String announced = ReplacementCleanup.cleanupPhysicalId(r);
        ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id));

        assertEquals(List.of(), deleted, "a stub created nothing, so its id may name an entity the stack never owned");
        assertNull(announced);
    }

    @Test
    void aStubCarryingOnlyInternalAttributesBesideItsArnIsStillNeverOwedADelete() {
        StackResource r = resource("subnet-replacement");

        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet",
                CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true"));

        assertNull(ReplacementCleanup.cleanupPhysicalId(r));
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    /**
     * An older Floci migrated a stub without dropping the stub's Arn, so a real resource can still
     * carry it beside its own attributes. It names a real entity, so a rename owes its delete.
     */
    @Test
    void aRealResourceThatStillCarriesAStubArnIsOwedItsDelete() {
        StackResource r = resource("DashTwo");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, new ProvisionContext(null, "us-east-1", "000000000000", "stack", "Dashboard-1a2b3c4d"),
                Map.of("Arn", "arn:aws:stub:::Dashboard", "FlociDashboardNameMode", "generated"));

        assertEquals("Dashboard-1a2b3c4d", ReplacementCleanup.cleanupPhysicalId(r));
        ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id));
        assertEquals(List.of("Dashboard-1a2b3c4d"), deleted);
    }

    /**
     * A group attachment keeps its state in internal attributes only, so one an older Floci migrated
     * from a stub carries nothing else beside the stub Arn. Its id is not a stub's, so a replacement
     * owes its delete.
     */
    @Test
    void aMigratedResourceWithOnlyInternalAttributesBesideAStubArnIsOwedItsDelete() {
        StackResource r = resource("pool|group|other-user");
        r.setLogicalId("Membership");
        r.setResourceType("AWS::Cognito::UserPoolUserToGroupAttachment");

        ReplacementCleanup.record(r, new ProvisionContext(null, "us-east-1", "000000000000", "stack", "pool|group|user"),
                Map.of("Arn", CfnResourceDispatcher.stubArn("us-east-1", "Membership"),
                        "__FlociCognitoMemberships", "{\"pool|group|user\":[\"pool\",\"group\",\"user\"]}"));

        assertTrue(ReplacementCleanup.hasReplacement(r));
        assertEquals("pool|group|user", ReplacementCleanup.cleanupPhysicalId(r));
    }

    @Test
    void rollingBackAStubMigrationRestoresTheStubAndDeletesTheReplacement() {
        StackResource r = resource("subnet-replacement");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));

        assertEquals("Subnet-1a2b3c4d", r.getPhysicalId());
        assertEquals("arn:aws:stub:::Subnet", r.getAttributes().get("Arn"));
        assertEquals(List.of("subnet-replacement"), deleted);
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        AthenaCfnProvisioner.RECURSIVE_DELETE_ATTR,
        CfnPassedRoles.PASSED_ROLES_ATTR,
        CfnRollback.ECR_EMPTY_ON_DELETE_ATTR,
        DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR,
        DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR,
        DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ATTR,
        Ec2NetworkCfnProvisioner.EIP_ASSOCIATED_ATTR,
        Ec2SecurityGroupCfnProvisioner.EGRESS_RULES_ATTR,
        Ec2SecurityGroupCfnProvisioner.INGRESS_RULES_ATTR,
        ElastiCacheServerlessCfnProvisioner.CREATE_ONLY_ATTR,
        ElbClassicCfnPolicies.MANAGED,
        EmrCfnProvisioner.CLUSTER_APPLIED_ATTR,
        EmrCfnProvisioner.CLUSTER_SHAPE_ATTR,
        IamAccessKeyCfnProvisioner.SERIAL_ATTR,
        KmsReplicaKeyCfnProvisioner.PENDING_WINDOW_ATTR,
        LambdaVersionAliasCfnProvisioner.FOUND_ATTR,
        RedshiftServerlessCfnProvisioner.FINAL_SNAPSHOT_ATTR,
        RedshiftServerlessCfnProvisioner.RESTORED_FROM_ATTR,
        TransferCfnProvisioner.TEMPLATE_SSH_KEYS
    })
    void rollingBackAReplacementPutsTheRecordOfTheFormerEntityBack(String record) {
        StackResource r = resource("app-new");
        r.getAttributes().put(record, "of the replacement");
        ReplacementCleanup.record(r, update("app-old"), Map.of(record, "of the former"));

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> { }));

        assertEquals("app-old", r.getPhysicalId());
        assertEquals("of the former", r.getAttributes().get(record));
    }

    /** A former entity the stack gave nothing has no record, and does not get the replacement's. */
    @Test
    void rollingBackAReplacementLeavesNoRecordWhereTheFormerEntityHadNone() {
        StackResource r = resource("sg-new");
        r.getAttributes().put(Ec2SecurityGroupCfnProvisioner.INGRESS_RULES_ATTR, "of the replacement");
        ReplacementCleanup.record(r, update("sg-old"), Map.of());

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> { }));

        assertNull(r.getAttributes().get(Ec2SecurityGroupCfnProvisioner.INGRESS_RULES_ATTR));
    }

    private static ProvisionContext stubUpdate() {
        return new ProvisionContext(null, "us-east-1", "000000000000", "stack", "Subnet-1a2b3c4d");
    }

    /** A stub migrated under the stub's own id created that entity, so a rollback deletes it and puts the stub back. */
    @Test
    void rollingBackAStubMigrationThatKeptTheStubIdDeletesWhatItCreated() {
        StackResource r = resource("Subnet-1a2b3c4d");
        r.getAttributes().put("VpcId", "vpc-1a2b3c4d");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));
        assertNull(ReplacementCleanup.cleanupPhysicalId(r), "the commit path must never delete what the migration created");

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));

        assertEquals("Subnet-1a2b3c4d", r.getPhysicalId());
        assertEquals(Map.of("Arn", "arn:aws:stub:::Subnet"), r.getAttributes());
        assertEquals(List.of("Subnet-1a2b3c4d"), deleted);
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    /** The restored stub has no live entity, so the entity its rollback could not delete is owed under the stub's own id. */
    @Test
    void aSameIdStubRollbackWhoseDeleteFailedIsRetriedByTheNextCleanup() {
        StackResource r = resource("Subnet-1a2b3c4d");
        r.getAttributes().put("VpcId", "vpc-1a2b3c4d");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));

        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("DependencyViolation");
        }));

        assertEquals("Subnet-1a2b3c4d", ReplacementCleanup.cleanupPhysicalId(r));
        UpdateCleanupResult result = ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id));
        assertEquals(List.of("Subnet-1a2b3c4d"), deleted);
        assertTrue(result.complete());
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    @Test
    void mergingCarriesUnknownOrphansWithTheirAttemptsAndSkipsKnownOrOwnIds() {
        // The attempt's own id is left out of the record on purpose (complete/cleanupPhysicalId skip
        // it), which is why the engine merges the record onto the restored previous resource.
        StackResource attempted = resource("subnet-attempt");
        ReplacementCleanup.recordOrphan(attempted, "subnet-replacement", "AWS::EC2::Subnet", "us-east-1");
        ReplacementCleanup.recordOrphan(attempted, "subnet-old-orphan", "AWS::EC2::Subnet", "us-east-1");
        // one failed attempt already counted on both
        ReplacementCleanup.complete(attempted, (type, id, region) -> { throw new IllegalStateException("still in use"); });
        StackResource previous = resource("subnet-prior");
        ReplacementCleanup.recordOrphan(previous, "subnet-old-orphan", "AWS::EC2::Subnet", "us-east-1");

        ReplacementCleanup.mergeDisplaced(previous, attempted);

        String record = previous.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
        assertTrue(record.indexOf("subnet-old-orphan") == record.lastIndexOf("subnet-old-orphan"), "the known orphan is listed once: " + record);
        assertTrue(record.contains("\"physicalId\":\"subnet-replacement\",\"resourceType\":\"AWS::EC2::Subnet\",\"region\":\"us-east-1\",\"retainable\":false,\"cleanupAttempts\":1"),
                "the new orphan keeps its attempt count: " + record);
        List<String> owed = new ArrayList<>();
        ReplacementCleanup.complete(previous, (type, id, region) -> owed.add(id));
        assertEquals(List.of("subnet-old-orphan", "subnet-replacement"), owed);
        assertFalse(ReplacementCleanup.hasReplacement(previous));
    }

    /** The failed update never got as far as recording what it replaced, so nothing else names the replacement. */
    @Test
    void mergingHasTheContinuedRollbackDeleteTheReplacementOfTheFailedUpdate() {
        StackResource attempted = resource("subnet-2");
        ReplacementCleanup.recordOrphan(attempted, "subnet-2", "AWS::EC2::Subnet", "us-east-1",
                Map.of("VpcId", "vpc-new"));
        ReplacementCleanup.retryOrphan(attempted, "subnet-2");
        StackResource previous = resource("subnet-1");

        ReplacementCleanup.mergeDisplaced(previous, attempted);

        assertEquals("subnet-2", ReplacementCleanup.rollbackDeletes(previous));
        assertEquals(Map.of("VpcId", "vpc-new"), ReplacementCleanup.owedAttributes(previous, "subnet-2"));
        List<String> deleted = new ArrayList<>();
        assertTrue(ReplacementCleanup.rollback(previous, (type, id, region) -> deleted.add(id)));
        assertEquals(List.of("subnet-2"), deleted);
        assertEquals("subnet-1", previous.getPhysicalId());
        assertFalse(ReplacementCleanup.retriesDelete(previous));
    }

    @Test
    void committedUpdateStillStopsAfterThreeFailuresAndAbandonsTheExhaustedEntity() {
        StackResource r = resource("subnet-prior");
        List<String> attempted = new ArrayList<>();
        ReplacementCleanup.recordOrphan(r, "subnet-replacement", r.getResourceType(), "us-east-1");
        ReplacementCleanup.Deleter unavailable = (type, id, region) -> {
            attempted.add(id);
            throw new IllegalStateException("still in use");
        };

        for (int attempt = 1; attempt <= 4; attempt++) {
            UpdateCleanupResult result = ReplacementCleanup.complete(r, unavailable);
            assertFalse(result.complete());
            assertEquals(Math.min(attempt, 3), result.attempts());
        }
        assertEquals(3, attempted.size());
        ReplacementCleanup.clear(r);
        assertFalse(ReplacementCleanup.hasReplacement(r));
        assertFalse(ReplacementCleanup.complete(r, unavailable).applicable());
    }

    @Test
    void mergingNothingLeavesTheTargetUntouched() {
        StackResource previous = resource("subnet-prior");

        ReplacementCleanup.mergeDisplaced(previous, resource("subnet-replacement"));

        assertNull(previous.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
    }

    @Test
    void aReplacementThatKeptItsPhysicalIdRollsBackWithoutADeleteAndDisplacesNothing() {
        StackResource r = resource("subnet-1");
        r.getAttributes().put("VpcId", "vpc-new");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"), true);

        assertFalse(ReplacementCleanup.hasReplacement(r));
        assertNull(ReplacementCleanup.cleanupPhysicalId(r));
        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals("subnet-1", r.getPhysicalId());
        assertEquals("vpc-old", r.getAttributes().get("VpcId"));
        assertEquals(List.of(), deleted);
        assertNull(r.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
    }

    @Test
    void theThreeArgumentRecordStillKeysTheReplacementOnAChangedPhysicalId() {
        StackResource inPlace = resource("subnet-1");
        ReplacementCleanup.record(inPlace, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertNull(inPlace.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        assertFalse(ReplacementCleanup.rollback(inPlace, (type, id, region) -> { }));

        StackResource replaced = resource("subnet-2");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(replaced, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertTrue(ReplacementCleanup.hasReplacement(replaced));
        assertEquals("subnet-1", ReplacementCleanup.cleanupPhysicalId(replaced));
        assertTrue(ReplacementCleanup.rollback(replaced, (type, id, region) -> deleted.add(id)));
        assertEquals("subnet-1", replaced.getPhysicalId());
        assertEquals(List.of("subnet-2"), deleted);
    }

    /** A retried rollback (ContinueUpdateRollback) re-attempts the delete that failed, then has nothing left to do. */
    @Test
    void rollback_afterTheReplacementDeleteFailed_retriesThatDeleteOnTheNextRollback() {
        StackResource r = failedReplacementRollback();
        List<String> deleted = new ArrayList<>();

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(type + ":" + id + ":" + region)));

        assertEquals(List.of("AWS::EC2::Subnet:subnet-2:us-east-1"), deleted);
        assertEquals("subnet-1", r.getPhysicalId());
        assertFalse(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
        assertFalse(ReplacementCleanup.hasReplacement(r));
        List<String> deletedAgain = new ArrayList<>();
        assertFalse(ReplacementCleanup.rollback(r, (type, id, region) -> deletedAgain.add(id)));
        assertEquals(List.of(), deletedAgain);
    }

    @Test
    void rollback_retryThatFailsAgain_keepsTheReplacementOwed() {
        StackResource r = failedReplacementRollback();

        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("DependencyViolation");
        }));

        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
        List<String> deleted = new ArrayList<>();
        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals(List.of("subnet-2"), deleted);
    }

    /**
     * A revert puts back what the prior entity uses, as it does its public attributes, while other
     * hidden keys, rollback bookkeeping, stay as they are.
     */
    @Test
    void rollback_restoresThePriorUsesAttributesAndKeepsOtherHiddenKeys() {
        StackResource r = resource("subnet-1");
        r.getAttributes().put("VpcId", "vpc-new");
        r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "PublicIp", "203.0.113.2");
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        Map<String, String> before = Map.of("VpcId", "vpc-old",
                CfnRollback.USES_ATTR_PREFIX + "PublicIp", "203.0.113.1", CfnRollback.ROLLBACK_OWNED_ATTR, "false");
        r.setPhysicalId("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), before);

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> { }));

        assertEquals("subnet-1", r.getPhysicalId());
        assertEquals("vpc-old", r.getAttributes().get("VpcId"));
        assertEquals("203.0.113.1", r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "PublicIp"));
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /** A new provision supersedes the failed rollback; the replacement stays owed to the next cleanup instead. */
    @Test
    void record_afterAFailedRollbackDelete_doesNotRetryThatDeleteOnTheNextRollback() {
        StackResource r = failedReplacementRollback();
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));

        assertFalse(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals(List.of(), deleted);
        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
    }

    /** A replacement whose delete is refused stays, owed to a later cleanup, and the resource is put back. */
    @Test
    void rollback_whoseReplacementIsKept_putsThePriorBackAndDeletesNothing() {
        StackResource r = resource("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertEquals("subnet-2", ReplacementCleanup.rollbackDeletes(r));
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.keepReplacement(r);

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals("subnet-1", r.getPhysicalId());
        assertEquals("vpc-old", r.getAttributes().get("VpcId"));
        assertEquals(List.of(), deleted);
        assertFalse(ReplacementCleanup.hasRollbackState(r));
        assertTrue(ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id)).complete());
        assertEquals(List.of("subnet-2"), deleted);
    }

    @Test
    void rollback_retryWhoseReplacementIsKept_isDoneAndLeavesItOwed() {
        StackResource r = failedReplacementRollback();
        assertEquals("subnet-2", ReplacementCleanup.rollbackDeletes(r));
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.keepReplacement(r);

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals(List.of(), deleted);
        assertEquals("subnet-1", r.getPhysicalId());
        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
    }

    @Test
    void rollbackDeletes_namesNoneWhereNothingWasReplacedOrTheReplacementWasThere() {
        StackResource inPlace = resource("subnet-1");
        ReplacementCleanup.record(inPlace, update("subnet-1"), Map.of());
        assertNull(ReplacementCleanup.rollbackDeletes(inPlace));

        StackResource takenOver = resource("subnet-2");
        ReplacementCleanup.record(takenOver, update("subnet-1"), Map.of(), true, false);
        assertNull(ReplacementCleanup.rollbackDeletes(takenOver));
    }

    /** What may not be deleted is not tried, reported with the reason, and forgotten as after three failures. */
    @Test
    void refuse_reportsTheReasonAndDeletesNothing() {
        StackResource r = resource("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        List<Map<String, String>> known = new ArrayList<>();
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.refuse(r, (type, id, attributes) -> {
            known.add(attributes);
            return Optional.of("not authorized to delete " + id);
        });
        UpdateCleanupResult result = ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id));

        assertEquals(List.of(Map.of("VpcId", "vpc-old")), known);
        assertEquals(new UpdateCleanupResult(true, false, "subnet-1", 3, "not authorized to delete subnet-1"), result);
        assertEquals(List.of(), deleted);
        ReplacementCleanup.clear(r);
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    /** Each entity is asked for with what was known of it, also one an earlier update left behind. */
    @Test
    void refuse_knowsEachEntityByItsOwnAttributes() {
        StackResource r = resource("subnet-2");
        r.getAttributes().put("VpcId", "vpc-attempted");
        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("DependencyViolation");
        }));
        r.setPhysicalId("subnet-3");
        Map<String, String> old = Map.of("VpcId", "vpc-old", CfnHandlerAccess.IDENTIFIER_ATTR, "{\"A\":\"b\"}");
        Map<String, String> before = new HashMap<>(old);
        before.put("__FlociUsesGroup", "sg-1");
        ReplacementCleanup.record(r, update("subnet-1"), before);
        Map<String, Map<String, String>> known = new HashMap<>();

        ReplacementCleanup.refuse(r, (type, id, attributes) -> {
            known.put(id, attributes);
            return Optional.empty();
        });

        assertEquals(Map.of("subnet-1", old, "subnet-2", Map.of("VpcId", "vpc-attempted")), known);
        ReplacementCleanup.rollback(r, (type, id, region) -> { });
        assertEquals(old.get(CfnHandlerAccess.IDENTIFIER_ATTR),
                r.getAttributes().get(CfnHandlerAccess.IDENTIFIER_ATTR));
    }

    @Test
    void refuse_asksNothingForAnEntityThatIsRetained() {
        StackResource r = resource("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), Map.of());
        r.setUpdateReplacePolicy("Retain");

        ReplacementCleanup.refuse(r, (type, id, attributes) -> {
            throw new AssertionError("asked for " + id);
        });

        assertTrue(ReplacementCleanup.complete(r, (type, id, region) -> { }).complete());
    }

    /** Replaces subnet-1 with subnet-2, then rolls back with a delete of subnet-2 that fails. */
    /** A fact the displaced entity's delete needs stays with it through a failed delete, and goes with it. */
    @Test
    void aNoteStaysWithTheDisplacedEntityThroughRetriesAndGoesWithIt() {
        StackResource r = resource("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));

        ReplacementCleanup.note(r, "subnet-1", "fact", "yes");
        ReplacementCleanup.note(r, "subnet-9", "fact", "no");

        assertEquals("yes", ReplacementCleanup.noted(r, "subnet-1", "fact"));
        assertNull(ReplacementCleanup.noted(r, "subnet-1", "other"));
        assertNull(ReplacementCleanup.noted(r, "subnet-9", "fact"), "an entity not owed takes no note");
        assertFalse(ReplacementCleanup.complete(r, (type, id, region) -> {
            throw new IllegalStateException("still in use");
        }).complete());
        assertEquals("yes", ReplacementCleanup.noted(r, "subnet-1", "fact"));
        assertTrue(ReplacementCleanup.complete(r, (type, id, region) -> { }).complete());
        assertNull(ReplacementCleanup.noted(r, "subnet-1", "fact"));
    }

    @Test
    void aNoteOnAResourceThatDisplacedNothingIsNotKept() {
        StackResource r = resource("subnet-1");

        ReplacementCleanup.note(r, "subnet-1", "fact", "yes");

        assertNull(ReplacementCleanup.noted(r, "subnet-1", "fact"));
        assertNull(r.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
    }

    private static StackResource failedReplacementRollback() {
        StackResource r = resource("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("DependencyViolation");
        }));
        assertEquals("subnet-1", r.getPhysicalId());
        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
        return r;
    }

    private static ProvisionContext update(String priorPhysicalId) {
        return new ProvisionContext(null, "us-east-1", "000000000000", "my-stack", priorPhysicalId);
    }
}
