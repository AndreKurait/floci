package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.GlobalCluster;
import io.floci.aws.services.rds.model.GlobalClusterMember;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::GlobalCluster} in isolation, with only {@link RdsService} mocked. */
class RdsGlobalClusterCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::RDS::GlobalCluster";
    private static final String ID = "world";
    private static final String MEMBER = "arn:aws:rds:us-east-1:000000000000:cluster:first";
    private static final String UNPROTECTED = """
            {"GlobalClusterIdentifier":"World","Engine":"aurora-postgresql","EngineVersion":"15.4"}""";
    private static final String BEFORE = UNPROTECTED.replace("}", ",\"DeletionProtection\":false}");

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
                 "Tags":[{"Key":"env","Value":"dev"}]}""", null);

        assertEquals(ID, created.getPhysicalId());
        verify(rds).createGlobalCluster(ID, "first", null, null, null, null, true, Map.of("env", "dev"), REGION);
    }

    @Test
    void aTemplateThatSetsTheReadOnlyEndpointCreatesNothing() {
        ProvisionContexts.assertReadOnlyRefused(provisioner, BEFORE, "GlobalEndpoint");

        verifyNoInteractions(rds);
    }

    @Test
    void anIdentifierThatIsTakenIsAnsweredAsCloudFormationDoes() {
        when(rds.createGlobalCluster(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("GlobalClusterAlreadyExistsFault", "taken", 400));

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::RDS::GlobalCluster' with identifier '"
                + ID + "' already exists.", () -> provision(BEFORE, null));
    }

    @Test
    void anUpdateSendsAVersionOnlyWhenTheTemplateChangesIt() {
        provision(BEFORE.replace("false", "true"), BEFORE);
        verify(rds).modifyGlobalCluster(ID, null, true, null, true);

        provision(BEFORE.replace("15.4", "16.3"), BEFORE);
        verify(rds).modifyGlobalCluster(ID, null, false, "16.3", true);
    }

    @Test
    void aRollbackPutsBackDeletionProtectionAndTheStacksTagsButNoVersion() {
        global.setDeletionProtection(true);
        StackResource updated = provision(BEFORE.replace("15.4", "16.3").replace("false", """
                false,"Tags":[{"Key":"env","Value":"prod"},{"Key":"new","Value":"1"}]"""), BEFORE);

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).modifyGlobalCluster(ID, null, true, null, null);
        verify(rds).removeTagsFromResource(global.getGlobalClusterArn(), List.of("new"), REGION);
        verify(rds).addTagsToResource(global.getGlobalClusterArn(), Map.of("env", "dev"), REGION);
    }

    /** AWS's handler sends the template's value with every update and rollback, and none when the template has none. */
    @Test
    void aRollbackLeavesTheDeletionProtectionThatNoTemplateNames() {
        StackResource updated = provision(UNPROTECTED.replace("15.4", "16.3"), UNPROTECTED);
        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).modifyGlobalCluster(ID, null, null, "16.3", true);
        verify(rds).modifyGlobalCluster(ID, null, null, null, null);

        global.setDeletionProtection(true);
        assertTrue(provisioner.rollbackUpdate(provision(UNPROTECTED, BEFORE)));

        verify(rds).modifyGlobalCluster(ID, null, true, null, null);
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
        AwsRefusals.assertRefused("InvalidGlobalClusterStateFault", "no", () -> provisioner.delete(TYPE, ID, REGION));

        global.setDeletionProtection(false);
        global.setMembers(List.of(new GlobalClusterMember(MEMBER, true),
                new GlobalClusterMember(MEMBER.replace("us-east-1", "eu-west-1"), false)));
        AwsRefusals.assertRefused("InvalidGlobalClusterStateFault", "no", () -> provisioner.delete(TYPE, ID, REGION));

        verify(rds, never()).removeFromGlobalCluster(any(), any(), any());
    }

    @Test
    void aGlobalClusterThatIsGoneIsDeleted() {
        when(rds.describeGlobalCluster(ID)).thenThrow(new AwsException("GlobalClusterNotFoundFault", "no", 404));

        provisioner.delete(TYPE, ID, REGION);

        verify(rds, never()).deleteGlobalCluster(any());
    }

    private StackResource provision(String properties, String before) {
        return ProvisionContexts.provisioned(provisioner, ID, properties, before);
    }
}
