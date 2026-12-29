package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.testing.LegacyOwnerContract;

import java.util.List;
import java.util.Set;

import static org.mockito.Mockito.mock;

/**
 * Clusters saved before stores kept accounts apart sit under bare keys. A cluster goes to the account its ARN names;
 * one that names no usable account is the default account's.
 */
class MskLegacyOwnerTest extends LegacyOwnerContract {

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("msk-clusters.json", arn(OWNER, "cluster/legacy/0000-1111"), "kafka",
                        "cluster/legacy/0000-1111", MskLegacyOwnerTest::cluster));
    }

    @Override
    protected Set<String> createdWithAnAccount() {
        return Set.of("msk-configurations.json", "msk-cluster-policies.json");
    }

    @Override
    protected void start(StorageFactory stores) {
        new MskService(stores, mock(EmulatorConfig.class), regions, mock(RedpandaManager.class),
                mock(MskBrokerAddresses.class), mock(MskClusterKeys.class));
    }

    private static String arn(String account, String resource) {
        return "arn:aws:kafka:" + REGION + ":" + account + ":" + resource;
    }

    private static MskCluster cluster(String arn) {
        MskCluster cluster = new MskCluster();
        cluster.setClusterArn(arn);
        return cluster;
    }
}
