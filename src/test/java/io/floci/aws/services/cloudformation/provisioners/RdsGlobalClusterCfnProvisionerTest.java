package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.GlobalCluster;
import io.floci.aws.services.rds.model.GlobalClusterMember;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::GlobalCluster} in isolation, with only {@link RdsService} mocked. */
class RdsGlobalClusterCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::RDS::GlobalCluster";
    private static final String ID = "world";
    private static final String MEMBER = "arn:aws:rds:us-east-1:000000000000:cluster:first";
    private static final String BEFORE = """
            {"GlobalClusterIdentifier":"World","Engine":"aurora-postgresql","EngineVersion":"15.4",
             "DeletionProtection":false}""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RdsService rds = mock(RdsService.class);
    private final RdsGlobalClusterCfnProvisioner provisioner = new RdsGlobalClusterCfnProvisioner(rds);
    private final GlobalCluster global = new GlobalCluster();

    @BeforeEach
    void setUp() {
        global.setGlobalClusterArn("arn:aws:rds::000000000000:global-cluster:world");
        global.setTags(Map.of("env", "dev", "owner", "ops"));
        when(rds.describeGlobalCluster(ID)).thenReturn(global);
        when(rds.modifyGlobalCluster(eq(ID), any(), any(), any(), any())).thenReturn(global);
    }

    @Test
    void createsTheGlobalClusterUnderItsIdentifierInLowerCase() {
        StackResource created = provision("""
                {"GlobalClusterIdentifier":"World","SourceDBClusterIdentifier":"first","DeletionProtection":"true",
                 "EngineLifecycleSupport":"open-source-rds-extended-support-disabled",
                 "Tags":[{"Key":"env","Value":"dev"}]}""", null);

        assertEquals(ID, created.getPhysicalId());
        verify(rds).createGlobalCluster(ID, "first", null, null, null, null, true,
                "open-source-rds-extended-support-disabled", Map.of("env", "dev"), REGION);
    }

    @Test
    void anUpdateSendsAVersionOnlyWhenTheTemplateChangesIt() {
        provision(BEFORE.replace("false", "true"), BEFORE);
        verify(rds).modifyGlobalCluster(ID, null, true, null, true);

        provision(BEFORE.replace("15.4", "16.3"), BEFORE);
        verify(rds).modifyGlobalCluster(ID, null, false, "16.3", true);
    }

    @Test
    void aChangedLifecycleSupportIsRefusedBeforeAnythingChanges() {
        AwsException refused = assertThrows(AwsException.class, () -> provision(BEFORE.replace("}",
                ",\"EngineLifecycleSupport\":\"open-source-rds-extended-support-disabled\"}"), BEFORE));

        assertEquals("EngineLifecycleSupport cannot be modified.", refused.getMessage());
        verify(rds, never()).modifyGlobalCluster(any(), any(), any(), any(), any());
        verify(rds, never()).replaceTags(anyString(), any(), any());
    }

    @Test
    void aRollbackPutsBackDeletionProtectionAndTheStacksTagsButNoVersion() {
        global.setDeletionProtection(true);
        StackResource updated = provision(BEFORE.replace("15.4", "16.3").replace("false", """
                false,"Tags":[{"Key":"env","Value":"prod"},{"Key":"new","Value":"1"}]"""), BEFORE);

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).modifyGlobalCluster(ID, null, true, null, null);
        verify(rds).replaceTags(global.getGlobalClusterArn(), Map.of("env", "dev"), List.of("new"));
    }

    /** AWS's handler sends the template's value with every update and rollback, and none when the template has none. */
    @Test
    void aRollbackLeavesTheDeletionProtectionThatTheTemplateDoesNotName() {
        String before = BEFORE.replaceAll(",\\s*\"DeletionProtection\":false", "");
        StackResource updated = provision(before.replace("15.4", "16.3"), before);
        global.setDeletionProtection(true);
        assertEquals(mapper.readTree(updated.getAttributes().get(RdsCfnLifecycle.SNAPSHOT_ATTR)),
                provisioner.undoRecordsNow(updated).get(RdsCfnLifecycle.SNAPSHOT_ATTR));

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).modifyGlobalCluster(ID, null, null, "16.3", true);
        verify(rds).modifyGlobalCluster(ID, null, null, null, null);

        StackResource dropped = provision(before, BEFORE);
        assertTrue(provisioner.rollbackUpdate(dropped));

        verify(rds).modifyGlobalCluster(ID, null, true, null, null);
    }

    /** Only the right to the tags is asked for then, so deletion protection given in the meantime stays. */
    @Test
    void aRollbackOfTheTagsAloneLeavesDeletionProtection() {
        JsonNode before = mapper.readTree(BEFORE);
        JsonNode after = mapper.readTree(BEFORE.replace("false", """
                false,"Tags":[{"Key":"env","Value":"prod"}]"""));
        StackResource updated = ProvisionContexts.resource(TYPE, "World");
        updated.setPhysicalId(ID);
        provisioner.provision(updated, after, ProvisionContexts.changing(TYPE, ID, before, after));
        verify(rds).replaceTags(global.getGlobalClusterArn(), Map.of("env", "prod"), List.of());

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).replaceTags(global.getGlobalClusterArn(), Map.of("env", "dev"), List.of());
        verify(rds, never()).modifyGlobalCluster(any(), any(), any(), any(), any());
    }

    @Test
    void aDeleteDetachesTheLastMemberFirst() {
        global.setMembers(List.of(new GlobalClusterMember(MEMBER, true)));

        provisioner.delete(TYPE, ID, REGION);

        InOrder order = inOrder(rds);
        order.verify(rds).removeFromGlobalCluster(ID, MEMBER, REGION);
        order.verify(rds).deleteGlobalCluster(ID);
    }

    @Test
    void aDeleteThatWillBeRefusedDetachesNothing() {
        when(rds.deleteGlobalCluster(ID)).thenThrow(new AwsException("InvalidGlobalClusterStateFault", "no", 400));
        global.setMembers(List.of(new GlobalClusterMember(MEMBER, true)));
        global.setDeletionProtection(true);
        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, ID, REGION));

        global.setDeletionProtection(false);
        global.setMembers(List.of(new GlobalClusterMember(MEMBER, true),
                new GlobalClusterMember(MEMBER.replace("us-east-1", "eu-west-1"), false)));
        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, ID, REGION));

        verify(rds, never()).removeFromGlobalCluster(any(), any(), any());
    }

    @Test
    void aGlobalClusterThatIsGoneIsDeleted() {
        when(rds.describeGlobalCluster(ID)).thenThrow(new AwsException("GlobalClusterNotFoundFault", "no", 404));

        provisioner.delete(TYPE, ID, REGION);

        verify(rds, never()).deleteGlobalCluster(any());
    }

    private StackResource provision(String properties, String before) {
        StackResource resource = new StackResource();
        resource.setLogicalId("World");
        resource.setResourceType(TYPE);
        resource.setPhysicalId(before == null ? null : ID);
        resource.setAttributes(new HashMap<>());
        provisioner.provision(resource, mapper.readTree(properties), new ProvisionContext(
                ProvisionContexts.passthroughEngine(), REGION, "000000000000", "my-stack",
                before == null ? null : ID, event -> { }, before == null ? null : mapper.readTree(before)));
        return resource;
    }
}
