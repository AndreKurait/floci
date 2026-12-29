package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What becomes of a cluster of the RDS family that a stack replaces or deletes under the {@code Snapshot} policy: the
 * same cases for each service, whose calls a subclass gives.
 *
 * @param <S> the service, a mock
 */
abstract class ClusterSnapshotPolicyCases<S> {

    static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SNAPSHOT = "old-name-abcdefghijklmnopqrstuvwx";

    final S service;
    final InPlaceCfnLifecycle provisioner;
    private final String type;
    private final String product;
    private final String template;

    /** @param template the properties of the cluster {@code new-name} */
    ClusterSnapshotPolicyCases(S service, Function<S, InPlaceCfnLifecycle> provisioner, String type, String product,
                               String template) {
        this.service = service;
        this.provisioner = provisioner.apply(service);
        this.type = type;
        this.product = product;
        this.template = template;
    }

    /** Has the service hold a cluster, and say {@code status} of it. */
    abstract void onFile(String id, String resourceId, String status);

    /** Has the service refuse to describe the cluster. */
    abstract void onFile(String id, AwsException refusal);

    /** Has the service hold a snapshot of the cluster. */
    abstract void snapshotOnFile(String snapshotId, String clusterId);

    abstract void takeSnapshot(S of, String snapshotId, String clusterId, Map<String, String> tags);

    abstract void deleteSnapshot(S of, String snapshotId);

    abstract void deleteCluster(S of, String id);

    abstract void verifyNoClusterIsMade();

    @BeforeEach
    void clustersOnFile() {
        onFile("old-name", "cluster-ABCDEFGHIJKLMNOPQRSTUVWX", "available");
        onFile("new-name", "cluster-ZYXWVUTSRQPONMLKJIHGFEDC", "available");
    }

    /** A delete that failed left a snapshot of {@code old-name}. */
    private void stubEarlierSnapshot() {
        snapshotOnFile(SNAPSHOT, "old-name");
    }

    private void snapshotsFail() {
        takeSnapshot(doThrow(new AwsException("InvalidDBClusterStateFault", "not available", 400)).when(service),
                anyString(), eq("old-name"), anyMap());
    }

    static JsonNode json(String raw) {
        return MAPPER.readTree(raw);
    }

    CfnResourceDispatcher dispatcher(CfnResourceAccess access) {
        return new CfnResourceDispatcher(MAPPER, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, access);
    }

    /** An update of {@code old-name} into {@code new-name}, which the template cannot do in place. */
    private StackResource replace(CfnResourceAccess access, String updateReplacePolicy) {
        StackResource resource = dispatcher(access).provision("W", type, json(template),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "test-stack", MAPPER,
                        value -> value),
                "us-east-1", "000000000000", "test-stack", "old-name", Map.of(), event -> { },
                json(template.replace("new-name", "old-name")), null, null, null, null, null, updateReplacePolicy);
        resource.setUpdateReplacePolicy(updateReplacePolicy);
        return resource;
    }

    private StackResource replace(String updateReplacePolicy) {
        StackResource resource = replace(CfnResourceAccesses.unchecked(), updateReplacePolicy);
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        return resource;
    }

    private UpdateCleanupResult cleanUp(StackResource resource) {
        return dispatcher(CfnResourceAccesses.unchecked()).completeUpdate(resource, "us-east-1");
    }

    @Test
    void aReplacedClusterUnderSnapshotIsSnapshotBeforeItIsDeleted() {
        StackResource resource = replace("Snapshot");

        assertTrue(cleanUp(resource).complete());

        InOrder order = inOrder(service);
        takeSnapshot(order.verify(service), SNAPSHOT, "old-name", Map.of());
        deleteCluster(order.verify(service), "old-name");
    }

    @Test
    void aClusterSnapshotThatCannotBeTakenKeepsTheReplacedClusterOwedItsDelete() {
        snapshotsFail();
        StackResource resource = replace("Snapshot");

        assertFalse(cleanUp(resource).complete());

        deleteCluster(verify(service, never()), "old-name");
        assertEquals("old-name", provisioner.updateCleanupPhysicalId(resource), "still owed");
    }

    @Test
    void aRetryAfterAFailedDeleteReplacesTheClusterSnapshotWithAFreshOne() {
        deleteCluster(doThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400)).when(service), "old-name");
        StackResource resource = replace("Snapshot");
        assertFalse(cleanUp(resource).complete());
        stubEarlierSnapshot();
        deleteCluster(doThrow(new AwsException("DBClusterNotFoundFault", "gone", 404)).when(service), "old-name");

        assertTrue(cleanUp(resource).complete());

        InOrder order = inOrder(service);
        takeSnapshot(order.verify(service), SNAPSHOT, "old-name", Map.of());
        takeSnapshot(order.verify(service), SNAPSHOT + "-2", "old-name", Map.of());
        deleteSnapshot(order.verify(service), SNAPSHOT);
        deleteCluster(order.verify(service), "old-name");
    }

    @Test
    void aClusterAlreadyGoneIsDeletedWithoutASnapshot() {
        StackResource resource = replace("Snapshot");
        onFile("old-name", new AwsException("DBClusterNotFoundFault", "gone", 404));

        assertTrue(cleanUp(resource).complete());

        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
    }

    @Test
    void aReplacedClusterOtherwiseIsDeletedWithoutASnapshot() {
        StackResource deleted = replace("Delete");
        assertTrue(cleanUp(deleted).complete());

        StackResource unset = replace((String) null);
        assertTrue(cleanUp(unset).complete());

        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
        deleteCluster(verify(service, times(2)), "old-name");
    }

    @Test
    void aRetainedClusterIsNeitherSnapshotNorDeleted() {
        StackResource resource = replace("Retain");

        assertTrue(cleanUp(resource).complete());

        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
        deleteCluster(verify(service, never()), anyString());
    }

    @Test
    void aSnapshotIdTooLongForTheServiceIsCutAndStaysUniqueByTheResourceId() {
        String longName = "a".repeat(34) + "-" + "b".repeat(20);
        onFile(longName, "cluster-ABCDEFGHIJKLMNOPQRSTUVWX", "available");
        StackResource resource = new StackResource();
        resource.setResourceType(type);
        resource.setUpdateReplacePolicy("Snapshot");

        provisioner.displacedDeleter(resource).delete(type, longName, "us-east-1");

        ArgumentCaptor<String> ids = ArgumentCaptor.forClass(String.class);
        takeSnapshot(verify(service), ids.capture(), eq(longName), anyMap());
        assertEquals("a".repeat(34) + "-abcdefghijklmnopqrstuvwx", ids.getValue());
    }

    static String policyDenying(String... actions) {
        return """
                {"Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": [%s], "Resource": "*"}]}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")));
    }

    static void assertRefusedFor(StackResource resource, String action) {
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("AccessDenied", resource.getErrorCode());
        assertTrue(resource.getStatusReason().contains(action), resource.getStatusReason());
    }

    @Test
    void aReplacedClusterIsRefusedBeforeItIsMadeWhenNobodyMayDeleteOrSnapshotItsPredecessor() {
        StackResource noDelete = replace(CfnResourceAccesses.enforcing(policyDenying("rds:DeleteDBCluster")),
                "Snapshot");
        assertRefusedFor(noDelete, "rds:DeleteDBCluster");

        StackResource noSnapshot = replace(CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot")),
                "Snapshot");
        assertRefusedFor(noSnapshot, "rds:CreateDBClusterSnapshot");

        verifyNoClusterIsMade();
        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
    }

    @Test
    void aReplacedClusterIsRefusedWhenTheSnapshotItWouldTakeMayNotBeMade() {
        String policy = """
                {"Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": "rds:CreateDBClusterSnapshot",
                  "Resource": "arn:aws:rds:*:*:cluster-snapshot:old-name-*"}]}""";

        StackResource refused = replace(CfnResourceAccesses.enforcing(policy), "Snapshot");

        assertRefusedFor(refused, "rds:CreateDBClusterSnapshot");
        verifyNoClusterIsMade();
    }

    @Test
    void aReplacementIsNotAskedForTheSnapshotWhenThePolicyTakesNone() {
        CfnResourceAccess noSnapshot = CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot"));

        StackResource retained = replace(noSnapshot, "Retain");
        assertEquals("CREATE_COMPLETE", retained.getStatus(), retained.getStatusReason());
        StackResource deleted = replace(noSnapshot, "Delete");
        assertEquals("CREATE_COMPLETE", deleted.getStatus(), deleted.getStatusReason());
        StackResource allowed = replace(
                CfnResourceAccesses.enforcing(policyDenying("sqs:SendMessage")), "Snapshot");
        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());

        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
        deleteCluster(verify(service, never()), anyString());
    }

    /** A stack's delete of {@code old-name} under {@code deletionPolicy}, by a caller {@code access} decides on. */
    private void deleteWithStack(String deletionPolicy, CfnResourceAccess access) {
        StackResource resource = new StackResource();
        resource.setLogicalId("W");
        resource.setResourceType(type);
        resource.setPhysicalId("old-name");
        resource.setDeletionPolicy(deletionPolicy);
        dispatcher(access).delete(resource, "us-east-1");
    }

    @Test
    void aStackDeleteUnderSnapshotSnapshotsTheClusterBeforeItIsDeleted() {
        deleteWithStack("Snapshot", CfnResourceAccesses.unchecked());

        InOrder order = inOrder(service);
        takeSnapshot(order.verify(service), SNAPSHOT, "old-name", Map.of());
        deleteCluster(order.verify(service), "old-name");
    }

    @Test
    void aStackDeleteKeepsAClusterWhoseSnapshotCannotBeTaken() {
        snapshotsFail();

        AwsException failure = assertThrows(AwsException.class,
                () -> deleteWithStack("Snapshot", CfnResourceAccesses.unchecked()));

        assertEquals("Could not take the final snapshot " + SNAPSHOT + " of " + product + " cluster old-name, "
                + "so it was not deleted: not available", failure.getMessage());
        deleteCluster(verify(service, never()), anyString());
    }

    @Test
    void aRetriedStackDeleteKeepsTheSnapshotOfAClusterBeingDeletedAndReplacesAnyOther() {
        stubEarlierSnapshot();
        deleteWithStack("Snapshot", CfnResourceAccesses.unchecked());
        InOrder order = inOrder(service);
        takeSnapshot(order.verify(service), SNAPSHOT + "-2", "old-name", Map.of());
        deleteSnapshot(order.verify(service), SNAPSHOT);
        deleteCluster(order.verify(service), "old-name");

        onFile("old-name", "cluster-ABCDEFGHIJKLMNOPQRSTUVWX", "deleting");
        deleteWithStack("Snapshot", CfnResourceAccesses.unchecked());

        takeSnapshot(verify(service, times(1)), anyString(), anyString(), anyMap());
        deleteSnapshot(verify(service, times(1)), anyString());
        deleteCluster(verify(service, times(2)), "old-name");
    }

    @Test
    void aFreshSnapshotThatCannotBeTakenLeavesTheEarlierOneAndTheCluster() {
        stubEarlierSnapshot();
        snapshotsFail();

        assertThrows(AwsException.class, () -> deleteWithStack("Snapshot", CfnResourceAccesses.unchecked()));

        deleteSnapshot(verify(service, never()), anyString());
        deleteCluster(verify(service, never()), anyString());
    }

    @Test
    void aStackDeleteOfAClusterAlreadyGoneTakesNoSnapshot() {
        onFile("old-name", new AwsException("DBClusterNotFoundFault", "gone", 404));

        deleteWithStack("Snapshot", CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot")));

        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
        deleteCluster(verify(service), "old-name");
    }

    @Test
    void aStackDeleteIsRefusedBeforeTheSnapshotWhenTheCallerMayNotTakeIt() {
        CfnResourceAccess noSnapshot = CfnResourceAccesses.enforcing(policyDenying("rds:CreateDBClusterSnapshot"));

        AwsException refused = assertThrows(AwsException.class, () -> deleteWithStack("Snapshot", noSnapshot));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("rds:CreateDBClusterSnapshot"), refused.getMessage());
        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
        deleteCluster(verify(service, never()), anyString());

        deleteWithStack("Delete", noSnapshot);
        deleteWithStack(null, noSnapshot);
        takeSnapshot(verify(service, never()), anyString(), anyString(), anyMap());
        deleteCluster(verify(service, times(2)), "old-name");
    }
}
