package io.floci.aws.services.neptune;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.neptune.container.NeptuneContainerManager;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.model.NeptuneClusterSettings;
import io.floci.aws.services.neptune.model.NeptuneClusterSnapshot;
import io.floci.aws.services.neptune.model.NeptuneInstance;
import io.floci.aws.services.neptune.proxy.NeptuneProxyManager;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * Neptune clusters, instances and cluster snapshots saved before stores kept accounts apart sit under bare keys. Each
 * store gives one to the account its ARN names and to no other, and to the default account when the ARN names no
 * usable account.
 */
class NeptuneLegacyOwnerTest extends LegacyOwnerContract {

    private NeptuneService service;

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("neptune-clusters.json", REGION + "/legacy-c", "rds", "cluster:legacy-c",
                        NeptuneLegacyOwnerTest::cluster),
                Saved.byArn("neptune-instances.json", REGION + "/legacy-i", "rds", "db:legacy-i",
                        NeptuneLegacyOwnerTest::instance),
                Saved.byArn("neptune-cluster-snapshots.json", REGION + "/legacy-s", "rds",
                        "cluster-snapshot:legacy-s", NeptuneLegacyOwnerTest::snapshot));
    }

    @Override
    protected void start(StorageFactory stores) {
        service = new NeptuneService(mock(EmulatorConfig.class), regions, mock(NeptuneContainerManager.class),
                mock(NeptuneProxyManager.class), stores);
    }

    @Test
    void theOwnerOfLegacyValuesReadsThemThroughTheServiceAfterTheStart() {
        saveFor(OWNER);

        start();

        as(OWNER, () -> assertAll(
                () -> assertEquals("legacy-c", service.getDbCluster("legacy-c").getDbClusterIdentifier()),
                () -> assertEquals("legacy-i", service.getDbInstance("legacy-i").getDbInstanceIdentifier()),
                () -> assertEquals("legacy-s",
                        service.getDbClusterSnapshot("legacy-s").dbClusterSnapshotIdentifier())));
    }

    @Test
    void anotherAccountSeesNoneOfTheLegacyValuesThroughTheService() {
        saveFor(OWNER);

        start();

        as(OTHER, () -> assertAll(
                () -> assertThrows(AwsException.class, () -> service.getDbCluster("legacy-c")),
                () -> assertThrows(AwsException.class, () -> service.getDbInstance("legacy-i")),
                () -> assertThrows(AwsException.class, () -> service.getDbClusterSnapshot("legacy-s"))));
    }

    private static NeptuneCluster cluster(String arn) {
        NeptuneCluster cluster = new NeptuneCluster();
        cluster.setDbClusterIdentifier("legacy-c");
        cluster.setDbClusterArn(arn);
        return cluster;
    }

    private static NeptuneInstance instance(String arn) {
        NeptuneInstance instance = new NeptuneInstance();
        instance.setDbInstanceIdentifier("legacy-i");
        instance.setDbInstanceArn(arn);
        return instance;
    }

    private static NeptuneClusterSnapshot snapshot(String arn) {
        return new NeptuneClusterSnapshot("legacy-s", arn, "legacy-c", null, "1.3.2.1", false, Instant.EPOCH,
                Instant.EPOCH, NeptuneClusterSettings.defaults(), Map.of(), true, null);
    }
}
