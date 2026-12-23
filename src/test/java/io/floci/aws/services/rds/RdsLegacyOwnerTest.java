package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.export.PostgresSnapshotExporter;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.model.BlueGreenDeployment;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterAutomatedBackup;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyEndpoint;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.rds.model.EventSubscription;
import io.floci.aws.services.rds.model.ExportTask;
import io.floci.aws.services.rds.model.GlobalCluster;
import io.floci.aws.services.rds.model.Integration;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.RdsEvent;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.testing.LegacyOwnerContract;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * Instances, clusters, groups, proxies, snapshots, automated backups, events, export tasks and integrations saved
 * before stores kept accounts apart sit under bare keys. Each goes to the account its ARN (or, for an export task,
 * its account id) names; one that names no usable account is the default account's. The SQL dump of a snapshot or
 * an automated backup carries no ARN: it goes with the record it belongs to.
 */
class RdsLegacyOwnerTest extends LegacyOwnerContract {

    private static final String KEY = REGION + "::legacy";
    private static final String DUMPS = "rds-snapshot-data.json";
    private static final String SNAPSHOT_DUMP = KEY;
    private static final String CLUSTER_SNAPSHOT_DUMP = REGION + "::cluster-snapshot:legacy";
    private static final String BACKUP_DUMP = REGION + "::auto-backup:db-ABC";
    private static final String CLUSTER_BACKUP_DUMP = REGION + "::cluster-auto-backup:cluster-ABC";

    private RdsService service;

    @Override
    protected List<Saved> saved() {
        return List.of(
                byArn("rds-instances.json", KEY, "db:legacy", this::instance),
                byArn("rds-clusters.json", KEY, "cluster:legacy", this::cluster),
                byArn("rds-event-subscriptions.json", KEY, "es:legacy", this::eventSubscription),
                byArn("rds-cluster-endpoints.json", KEY, "cluster-endpoint:legacy", this::clusterEndpoint),
                byArn("rds-blue-green-deployments.json", KEY, "deployment:legacy", this::blueGreenDeployment),
                byArn("rds-proxy-endpoints.json", KEY, "db-proxy-endpoint:legacy", this::proxyEndpoint),
                byArn("rds-parameter-groups.json", KEY, "pg:legacy", this::parameterGroup),
                byArn("rds-cluster-parameter-groups.json", KEY, "cluster-pg:legacy", this::clusterParameterGroup),
                byArn("rds-option-groups.json", KEY, "og:legacy", this::optionGroup),
                byArn("rds-subnet-groups.json", KEY, "subgrp:legacy", this::subnetGroup),
                byArn("rds-proxies.json", KEY, "db-proxy:legacy", this::proxy),
                byArn("rds-proxy-target-groups.json", KEY, "target-group:prx-tg-legacy", this::proxyTargetGroup),
                byArn("rds-global-clusters.json", KEY, "global-cluster:legacy", this::globalCluster),
                byArn("rds-snapshots.json", KEY, "snapshot:legacy", this::snapshot),
                byArn("rds-cluster-snapshots.json", KEY, "cluster-snapshot:legacy", this::clusterSnapshot),
                byArn("rds-instance-automated-backups.json", REGION + "::db-ABC", "auto-backup:db-ABC",
                        this::instanceBackup),
                byArn("rds-cluster-automated-backups.json", REGION + "::cluster-ABC",
                        "cluster-auto-backup:cluster-ABC", this::clusterBackup),
                byArn("rds-events.json", "runtime-failure:legacy", "db:legacy", this::event),
                byArn("rds-integrations.json", "integration::" + KEY, "integration:legacy", this::integration),
                Saved.byAccountId("rds-export-tasks.json", "export-task::" + KEY, this::exportTask));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower(DUMPS, SNAPSHOT_DUMP, "dump"));
    }

    @Override
    protected Set<String> ownerless() {
        return Set.of("rds-certificate-overrides.json");
    }

    @Override
    protected void start(StorageFactory stores) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        service = new RdsService(mock(RdsContainerManager.class), mock(RdsProxyManager.class),
                mock(Ec2Service.class), regions, config, stores,
                mock(SecretsManagerService.class), mock(DockerHostResolver.class),
                mock(CurrentContainerNetworkResolver.class), mock(ResourceGroupsTaggingService.class),
                mock(KmsService.class), mock(CloudWatchMetricsService.class));
        new RdsExportTaskService(stores, service, mock(S3Service.class), mock(PostgresSnapshotExporter.class),
                regions, config, Clock.systemUTC());
        new RdsIntegrationService(stores, service, mock(RedshiftService.class),
                mock(RedshiftServerlessService.class), regions, Clock.systemUTC());
    }

    @Test
    void everyKindOfDumpGoesWithTheRecordItBelongsToAndToNoOtherAccount() {
        saveFor(OWNER);
        raw(DUMPS).put(CLUSTER_SNAPSHOT_DUMP, "dump");
        raw(DUMPS).put(BACKUP_DUMP, "dump");
        raw(DUMPS).put(CLUSTER_BACKUP_DUMP, "dump");

        start();

        assertEquals(Set.of(OWNER + "/" + SNAPSHOT_DUMP, OWNER + "/" + CLUSTER_SNAPSHOT_DUMP,
                OWNER + "/" + BACKUP_DUMP, OWNER + "/" + CLUSTER_BACKUP_DUMP), raw(DUMPS).keys());
    }

    @Test
    void aDumpGoesWithItsOwnKindOfRecordWhenAnotherKindHasTheSameName() {
        raw("rds-snapshots.json").put(KEY, snapshot(arn(OTHER, "snapshot:legacy")));
        raw("rds-cluster-snapshots.json").put(KEY, clusterSnapshot(arn(OWNER, "cluster-snapshot:legacy")));
        raw(DUMPS).put(SNAPSHOT_DUMP, "dump");
        raw(DUMPS).put(CLUSTER_SNAPSHOT_DUMP, "dump");

        start();

        assertEquals(Set.of(OTHER + "/" + SNAPSHOT_DUMP, OWNER + "/" + CLUSTER_SNAPSHOT_DUMP), raw(DUMPS).keys());
    }

    @Test
    void aDumpWhoseRecordNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsIt() {
        raw("rds-snapshots.json").put(KEY, snapshot("not-an-arn"));
        raw("rds-cluster-snapshots.json").put(KEY, clusterSnapshot(null));
        raw("rds-instance-automated-backups.json").put(REGION + "::db-ABC", instanceBackup("not-an-arn"));
        raw("rds-cluster-automated-backups.json").put(REGION + "::cluster-ABC", clusterBackup(null));
        raw(DUMPS).put(SNAPSHOT_DUMP, "dump");
        raw(DUMPS).put(CLUSTER_SNAPSHOT_DUMP, "dump");
        raw(DUMPS).put(BACKUP_DUMP, "dump");
        raw(DUMPS).put(CLUSTER_BACKUP_DUMP, "dump");

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + SNAPSHOT_DUMP, DEFAULT_ACCOUNT + "/" + CLUSTER_SNAPSHOT_DUMP,
                DEFAULT_ACCOUNT + "/" + BACKUP_DUMP, DEFAULT_ACCOUNT + "/" + CLUSTER_BACKUP_DUMP),
                raw(DUMPS).keys());
    }

    @Test
    void anIntegrationWhoseArnNamesNoAccountGoesToTheAccountItKeepsAndOneWhoseArnNamesOneToThatAccount() {
        Integration kept = integration("not-an-arn");
        kept.setAccountId(OWNER);
        Integration named = integration(arn(OTHER, "integration:named"));
        named.setAccountId(OWNER);
        raw("rds-integrations.json").put("integration::" + REGION + "::kept", kept);
        raw("rds-integrations.json").put("integration::" + REGION + "::named", named);

        start();

        assertEquals(Set.of(OWNER + "/integration::" + REGION + "::kept",
                OTHER + "/integration::" + REGION + "::named"), raw("rds-integrations.json").keys());
    }

    @Test
    void theOwnerOfALegacyInstanceFindsItAfterStartAndNoOtherAccountDoes() {
        raw("rds-instances.json").put(KEY, instance(arn(OWNER, "db:legacy")));

        start();

        as(OWNER, () -> assertEquals("legacy", service.getDbInstance("legacy", REGION).getDbInstanceIdentifier()));
        for (String account : List.of(OTHER, DEFAULT_ACCOUNT)) {
            as(account, () -> assertEquals("DBInstanceNotFound",
                    assertThrows(AwsException.class, () -> service.getDbInstance("legacy", REGION)).getErrorCode()));
        }
    }

    private static Saved byArn(String file, String key, String resource, Function<String, Object> value) {
        return Saved.byArn(file, key, "rds", resource, value);
    }

    private static String arn(String account, String resource) {
        return "arn:aws:rds:" + REGION + ":" + account + ":" + resource;
    }

    private Object instance(String arn) {
        DbInstance instance = new DbInstance();
        instance.setDbInstanceIdentifier("legacy");
        instance.setDbInstanceArn(arn);
        return instance;
    }

    private Object cluster(String arn) {
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterArn(arn);
        return cluster;
    }

    private Object eventSubscription(String arn) {
        EventSubscription subscription = new EventSubscription();
        subscription.setEventSubscriptionArn(arn);
        return subscription;
    }

    private Object clusterEndpoint(String arn) {
        DbClusterEndpoint endpoint = new DbClusterEndpoint();
        endpoint.setDbClusterEndpointArn(arn);
        return endpoint;
    }

    private Object blueGreenDeployment(String arn) {
        BlueGreenDeployment deployment = new BlueGreenDeployment();
        deployment.setBlueGreenDeploymentArn(arn);
        return deployment;
    }

    private Object proxyEndpoint(String arn) {
        DbProxyEndpoint endpoint = new DbProxyEndpoint();
        endpoint.setDbProxyEndpointArn(arn);
        return endpoint;
    }

    private Object parameterGroup(String arn) {
        DbParameterGroup group = new DbParameterGroup();
        group.setDbParameterGroupArn(arn);
        return group;
    }

    private Object clusterParameterGroup(String arn) {
        DbClusterParameterGroup group = new DbClusterParameterGroup();
        group.setDbClusterParameterGroupArn(arn);
        return group;
    }

    private Object optionGroup(String arn) {
        OptionGroup group = new OptionGroup();
        group.setOptionGroupArn(arn);
        return group;
    }

    private Object subnetGroup(String arn) {
        DbSubnetGroup group = new DbSubnetGroup();
        group.setDbSubnetGroupArn(arn);
        return group;
    }

    private Object proxy(String arn) {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyArn(arn);
        return proxy;
    }

    private Object proxyTargetGroup(String arn) {
        DbProxyTargetGroup group = new DbProxyTargetGroup();
        group.setTargetGroupArn(arn);
        return group;
    }

    private Object globalCluster(String arn) {
        GlobalCluster cluster = new GlobalCluster();
        cluster.setGlobalClusterArn(arn);
        return cluster;
    }

    private DbSnapshot snapshot(String arn) {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotArn(arn);
        return snapshot;
    }

    private DbClusterSnapshot clusterSnapshot(String arn) {
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterSnapshotArn(arn);
        return snapshot;
    }

    private DbInstanceAutomatedBackup instanceBackup(String arn) {
        DbInstanceAutomatedBackup backup = new DbInstanceAutomatedBackup();
        backup.setDbInstanceAutomatedBackupsArn(arn);
        return backup;
    }

    private DbClusterAutomatedBackup clusterBackup(String arn) {
        DbClusterAutomatedBackup backup = new DbClusterAutomatedBackup();
        backup.setDbClusterAutomatedBackupsArn(arn);
        return backup;
    }

    private Object event(String arn) {
        return new RdsEvent("legacy", "legacy", "db-instance", "message", List.of(), Instant.EPOCH, arn);
    }

    private Integration integration(String arn) {
        Integration integration = new Integration();
        integration.setIntegrationArn(arn);
        return integration;
    }

    private Object exportTask(String accountId) {
        ExportTask task = new ExportTask();
        task.setExportTaskIdentifier("legacy");
        task.setStatus(ExportTask.STATUS_COMPLETE);
        task.setAccountId(accountId);
        return task;
    }
}
