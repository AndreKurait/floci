package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::DBSnapshot} and {@code AWS::RDS::ClusterSnapshot}, with only {@link RdsService} mocked. */
class RdsSnapshotCfnProvisionersTest {

    private static final String REGION = "us-east-1";

    private enum Kind {
        INSTANCE("AWS::RDS::DBSnapshot", "snapshot", "DBSnapshotAlreadyExists", """
                {"DBSnapshotIdentifier":"daily","DBInstanceIdentifier":"orders",
                 "Tags":[{"Key":"env","Value":"dev"}]}"""),
        CLUSTER("AWS::RDS::ClusterSnapshot", "cluster-snapshot", "DBClusterSnapshotAlreadyExistsFault", """
                {"DBClusterSnapshotIdentifier":"daily","DBClusterIdentifier":"orders",
                 "Tags":[{"Key":"env","Value":"dev"}]}""");

        private final String type;
        private final String arn;
        private final String takenCode;
        private final String before;

        Kind(String type, String resource, String takenCode, String before) {
            this.type = type;
            this.arn = "arn:aws:rds:us-east-1:000000000000:" + resource + ":daily";
            this.takenCode = takenCode;
            this.before = before;
        }
    }

    private final RdsService rds = mock(RdsService.class);

    @BeforeEach
    void setUp() {
        DbSnapshot instance = new DbSnapshot();
        instance.setDbSnapshotArn(Kind.INSTANCE.arn);
        instance.setEngine(DatabaseEngine.POSTGRES);
        instance.setStorageType("gp3");
        instance.setAllocatedStorage(20);
        instance.setPort(5432);
        when(rds.describeDbSnapshots("daily", null, REGION)).thenReturn(List.of(instance));
        when(rds.createDbSnapshot("daily", "orders", Map.of("env", "dev"), REGION)).thenReturn(instance);
        DbClusterSnapshot cluster = new DbClusterSnapshot();
        cluster.setDbClusterSnapshotArn(Kind.CLUSTER.arn);
        cluster.setAllocatedStorage(20);
        cluster.setPort(5432);
        when(rds.describeDbClusterSnapshots("daily", null, null, REGION)).thenReturn(List.of(cluster));
        when(rds.createDbClusterSnapshot("daily", "orders", Map.of("env", "dev"), REGION)).thenReturn(cluster);
        when(rds.storedTags(any())).thenReturn(Map.of("env", "dev", "owner", "ops"));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void whatTheSnapshotLacksIsNoAttribute(Kind kind) {
        StackResource created = provision(kind, kind.before, null);

        assertEquals(kind.arn, created.getPhysicalId());
        assertEquals("false", created.getAttributes().get("IAMDatabaseAuthenticationEnabled"));
        assertFalse(created.getAttributes().containsKey("VpcId"));
        assertFalse(created.getAttributes().containsKey("SnapshotCreateTime"));
    }

    @ParameterizedTest
    @CsvSource({"INSTANCE,StorageType,'\"gp3\"'", "INSTANCE,AllocatedStorage,20", "INSTANCE,Port,5432",
            "CLUSTER,AllocatedStorage,20", "CLUSTER,Port,5432"})
    void anAttributeHasTheTypeOfTheSchema(Kind kind, String attribute, String expected) {
        StackResource created = provision(kind, kind.before, null);

        assertEquals(expected, provisioner(kind).attributeValue(kind.type, attribute,
                created.getAttributes().get(attribute)).toString());
    }

    @ParameterizedTest
    @CsvSource({"INSTANCE,DBSnapshotIdentifier", "INSTANCE,DBInstanceIdentifier",
            "CLUSTER,DBClusterSnapshotIdentifier", "CLUSTER,DBClusterIdentifier"})
    void aSnapshotWithoutARequiredPropertyIsNotTaken(Kind kind, String required) {
        ObjectNode props = (ObjectNode) ProvisionContexts.json(kind.before);
        props.remove(required);

        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [" + required
                + "] not found)", () -> provision(kind, props.toString(), null));

        verifyNoInteractions(rds);
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            INSTANCE, DBSnapshotArn Engine EngineVersion AllocatedStorage Status Port AvailabilityZone VpcId \
            InstanceCreateTime MasterUsername SnapshotType Iops OptionGroupName SnapshotCreateTime Encrypted \
            KmsKeyId StorageType LicenseModel IAMDatabaseAuthenticationEnabled DbiResourceId \
            OriginalSnapshotCreateTime StorageThroughput
            CLUSTER, DBClusterSnapshotArn AvailabilityZones Engine EngineVersion SnapshotType AllocatedStorage \
            Status Port VpcId ClusterCreateTime MasterUsername EngineMode LicenseModel StorageEncrypted KmsKeyId \
            IAMDatabaseAuthenticationEnabled DbClusterResourceId SnapshotCreateTime
            """)
    void aTemplateThatSetsAReadOnlyPropertyTakesNoSnapshot(Kind kind, String properties) {
        for (String property : properties.split(" ")) {
            ProvisionContexts.assertReadOnlyRefused(provisioner(kind), kind.before, property);
        }

        verifyNoInteractions(rds);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aNameThatIsTakenIsAnsweredAsCloudFormationDoes(Kind kind) {
        AwsException taken = new AwsException(kind.takenCode, "taken", 400);
        when(rds.createDbSnapshot(any(), any(), any(), any())).thenThrow(taken);
        when(rds.createDbClusterSnapshot(any(), any(), any(), any())).thenThrow(taken);

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + kind.type
                + "' with identifier 'daily' already exists.", () -> provision(kind, kind.before, null));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRollbackPutsBackTheStacksTagsAlone(Kind kind) {
        StackResource updated = provision(kind, kind.before.replace("dev", "prod"), kind.before);
        verify(rds).addTagsToResource(kind.arn, Map.of("env", "prod"), REGION);

        assertTrue(provisioner(kind).rollbackUpdate(updated));

        verify(rds).addTagsToResource(kind.arn, Map.of("env", "dev"), REGION);
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
        verifyNothingTaken();
    }

    /** The rollback of the later update runs over the resource as the committed one left it. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aLaterUpdateThatFailsLeavesWhatACommittedOneWrote(Kind kind) {
        StackResource committed = provision(kind, kind.before.replace("dev", "prod"), kind.before);
        provisioner(kind).completeUpdate(committed);
        assertEquals("CREATE_FAILED", ProvisionContexts.updated(provisioner(kind), committed,
                ProvisionContexts.json(kind.before), ProvisionContexts.json("{}")).getStatus());

        assertTrue(provisioner(kind).rollbackUpdate(committed));

        verify(rds, never()).addTagsToResource(kind.arn, Map.of("env", "dev"), REGION);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anUpdateWhoseTagsAreRefusedPutsTheOldOnesBack(Kind kind) {
        doThrow(new IllegalStateException()).when(rds).addTagsToResource(kind.arn, Map.of("env", "prod"), REGION);

        assertThrows(IllegalStateException.class,
                () -> provision(kind, kind.before.replace("dev", "prod"), kind.before));

        verify(rds).addTagsToResource(kind.arn, Map.of("env", "dev"), REGION);
        verifyNothingTaken();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aStubGetsASnapshot(Kind kind) {
        StackResource updated = ProvisionContexts.updated(provisioner(kind),
                ProvisionContexts.stub(kind.type, "Daily"), ProvisionContexts.json(kind.before),
                ProvisionContexts.json(kind.before));

        assertEquals(kind.arn, updated.getPhysicalId());
    }

    private void verifyNothingTaken() {
        verify(rds, never()).createDbSnapshot(any(), any(), any(), any());
        verify(rds, never()).createDbClusterSnapshot(any(), any(), any(), any());
    }

    private StackResource provision(Kind kind, String properties, String before) {
        return ProvisionContexts.provisioned(provisioner(kind), kind.arn, properties, before);
    }

    private CfnResourceProvisioner provisioner(Kind kind) {
        return switch (kind) {
            case INSTANCE -> new RdsDbSnapshotCfnProvisioner(rds);
            case CLUSTER -> new RdsDbClusterSnapshotCfnProvisioner(rds);
        };
    }
}
