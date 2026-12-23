package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskConfiguration;
import io.floci.aws.services.msk.model.MskScramAssociations;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.testing.LegacyOwnerContract;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

import static org.mockito.Mockito.mock;

/**
 * Clusters and configurations saved before stores kept accounts apart sit under bare keys, and the SCRAM secrets
 * associated with a cluster under the cluster's ARN. A cluster or configuration goes to the account its ARN names; the
 * associations, which carry no ARN, go to the account their key, the cluster's ARN, names. A record that names no
 * usable account is the default account's.
 */
class MskLegacyOwnerTest extends LegacyOwnerContract {

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("msk-clusters.json", arn(OWNER, "cluster/legacy/0000-1111"), "kafka",
                        "cluster/legacy/0000-1111", MskLegacyOwnerTest::cluster),
                Saved.byArn("msk-configurations.json", arn(OWNER, "configuration/legacy/0000-1111"), "kafka",
                        "configuration/legacy/0000-1111", MskLegacyOwnerTest::configuration),
                Saved.byArnInKey("msk-scram-associations.json", "kafka", "cluster/legacy/0000-1111", "",
                        new MskScramAssociations()));
    }

    @Override
    protected void start(StorageFactory stores) {
        new MskService(stores, mock(EmulatorConfig.class), regions, mock(RedpandaManager.class),
                mock(MskBrokerAddresses.class));
        new MskScramSecretsService(stores, mock(EmulatorConfig.class), mock(MskService.class),
                mock(RedpandaManager.class), mock(SecretsManagerService.class), mock(KmsService.class),
                mock(ScramSecretAccess.class), JacksonConfig.jsonMapper(), mock(ScheduledExecutorService.class),
                mock(ExecutorService.class));
    }

    private static String arn(String account, String resource) {
        return "arn:aws:kafka:" + REGION + ":" + account + ":" + resource;
    }

    private static MskCluster cluster(String arn) {
        MskCluster cluster = new MskCluster();
        cluster.setClusterArn(arn);
        return cluster;
    }

    private static MskConfiguration configuration(String arn) {
        MskConfiguration configuration = new MskConfiguration();
        configuration.setArn(arn);
        return configuration;
    }
}
