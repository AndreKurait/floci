package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.EventSubscription;
import io.floci.aws.services.redshift.model.Integration;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshift.spectrum.SpectrumCatalog;
import io.floci.aws.services.redshift.spectrum.SpectrumColumn;
import io.floci.aws.services.redshift.spectrum.SpectrumExternalSchema;
import io.floci.aws.services.redshift.spectrum.SpectrumExternalTable;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.LegacyOwnerContract;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * Redshift records saved before stores kept accounts apart. A cluster names no account, so it stays the default
 * account's, with what names none either.
 */
class RedshiftLegacyOwnerTest extends LegacyOwnerContract {

    private static final String LAKE_ROLE = "arn:aws:iam::" + OWNER + ":role/lake";
    private static final String SNAPSHOTS = "redshift-snapshots.json";

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn(SNAPSHOTS, "before-upgrade", "redshift", "snapshot:sales/before-upgrade",
                        arn -> snapshot(arn, "manual")),
                Saved.byArn("redshift-snapshot-copies.json", REGION + "::before-upgrade", "redshift",
                        "snapshot:sales/before-upgrade", arn -> snapshot(arn, "manual")),
                Saved.byArn("redshift-integrations.json", "i-1", "redshift", "integration:i-1",
                        arn -> integration(arn, null)),
                Saved.byAccountId("redshift-event-subscriptions.json", REGION + "::alerts",
                        RedshiftLegacyOwnerTest::subscription),
                spectrum("redshift-spectrum-schemas.json", ":dev:lake", account ->
                        new SpectrumExternalSchema(account, "dev", "lake", "s3://lake/raw/", LAKE_ROLE)),
                spectrum("redshift-spectrum-tables.json", ":dev:lake:orders", account ->
                        new SpectrumExternalTable(account, "dev", "lake", "orders",
                                List.of(new SpectrumColumn("id", SpectrumColumn.Type.INTEGER)),
                                "s3://lake/raw/orders/", ',', '"', '\\', "", 0)));
    }

    @Override
    protected Set<String> ownerless() {
        return Set.of("redshift-clusters.json", "redshift-parameter-groups.json", "redshift-subnet-groups.json",
                "redshift-snapshot-copy-grants.json", "redshift-snapshot-schedules.json",
                "redshift-automated-snapshot-state.json", "redshift-events.json", "redshift-scheduled-actions.json",
                "redshift-table-restores.json");
    }

    @Override
    protected void start(StorageFactory stores) {
        RedshiftService redshift = new RedshiftService(stores, mock(RedshiftContainerManager.class),
                mock(EmulatorConfig.class), regions, mock(RedshiftProxyManager.class), mock(DockerHostResolver.class),
                new RedshiftCredentialBroker(), allowServiceCalls());
        redshift.migrateRegionalRecords();
        new RedshiftEventService(stores, mock(SnsService.class), allowServiceCalls(), regions,
                JacksonConfig.jsonMapper());
        new RedshiftScheduledActionService(stores, redshift, mock(RedshiftScheduledActionAuthorizer.class), regions);
        new RedshiftTableRestoreService(stores, redshift, mock(RedshiftTableRestorer.class), regions,
                Clock.systemUTC());
        new SpectrumCatalog(stores);
    }

    /** Else the next sweep would remove it: its cluster would be another account's. */
    @Test
    void anAutomatedSnapshotStaysWithItsCluster() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("sales");
        raw("redshift-clusters.json").put("sales", cluster);
        raw(SNAPSHOTS).put("rs-1", snapshot("arn:aws:redshift:" + REGION + ":" + OWNER + ":snapshot:sales/rs-1",
                "automated"));

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/rs-1"), raw(SNAPSHOTS).keys());
    }

    /** An external schema or table, whose key starts with the account ID it keeps, never an empty one. */
    private static Saved spectrum(String file, String name, Function<String, Object> value) {
        return new Saved(file, account -> account, List.of("12345", "abcdefghijkl"), account -> account + name, value);
    }

    private static Snapshot snapshot(String arn, String type) {
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier("before-upgrade");
        snapshot.setClusterIdentifier("sales");
        snapshot.setSnapshotArn(arn);
        snapshot.setSnapshotType(type);
        return snapshot;
    }

    private static Integration integration(String arn, String accountId) {
        Integration integration = new Integration();
        integration.setIntegrationArn(arn);
        integration.setAccountId(accountId);
        return integration;
    }

    private static EventSubscription subscription(String accountId) {
        EventSubscription subscription = new EventSubscription();
        subscription.setCustSubscriptionId("alerts");
        subscription.setCustomerAwsId(accountId);
        return subscription;
    }
}
