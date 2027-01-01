package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.cloudformation.provisioners.RedshiftClusterCfnProvisioner;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A stack's update of a cluster against the snapshots Floci keeps of it and their copies in another Region. */
class RedshiftCfnServiceTest {

    private static final String TYPE = "AWS::Redshift::Cluster";
    private static final String REGION = "us-east-1";
    private static final String COPIES = "us-west-2";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String RETENTION = """
            , "AutomatedSnapshotRetentionPeriod": %d""";
    private static final String COPYING = """
            , "DestinationRegion": "us-west-2", "SnapshotCopyRetentionPeriod": %d""";
    private static final String GRANT = """
            , "SnapshotCopyGrantName": "former-grant\"""";
    private static final String BEFORE = RETENTION.formatted(30) + COPYING.formatted(30) + GRANT;
    private static final String REFUSED_POLICY = """
            , "NamespaceResourcePolicy": ["not an object"]""";
    private static final List<String> ALL = List.of("day-10", "day-2", "day-20");

    @TempDir
    private Path directory;

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AccountAwareStorageBackend<Cluster> clusters = storage.create("redshift", "redshift-clusters.json",
            new TypeReference<Map<String, Cluster>>() { });
    private final AccountAwareStorageBackend<Snapshot> snapshots = storage.create("redshift",
            "redshift-snapshots.json", new TypeReference<Map<String, Snapshot>>() { });
    private final AccountAwareStorageBackend<Snapshot> copies = storage.create("redshift",
            "redshift-snapshot-copies.json", new TypeReference<Map<String, Snapshot>>() { });
    private RedshiftService service;

    @BeforeEach
    void aClusterWithSnapshotsAndCopies() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        service = new RedshiftService(storage, mock(RedshiftContainerManager.class), config, regions,
                mock(RedshiftProxyManager.class), mock(DockerHostResolver.class), new RedshiftCredentialBroker(),
                allowServiceCalls());
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        cluster.setNodeType("dc2.large");
        cluster.setMasterUsername("admin");
        cluster.setClusterStatus("available");
        cluster.setSnapshotRegion(REGION);
        cluster.setAutomatedSnapshotRetentionPeriod(30);
        cluster.setSnapshotCopyDestinationRegion(COPIES);
        cluster.setSnapshotCopyRetentionPeriod(30);
        cluster.setSnapshotCopyManualRetentionPeriod(-1);
        cluster.setSnapshotCopyGrantName("former-grant");
        cluster.setSnapshotCopyEnabledAt(Instant.now().minus(Duration.ofDays(40)));
        clusters.put("warehouse", cluster);
        for (int days : new int[]{2, 10, 20}) {
            Snapshot snapshot = new Snapshot();
            snapshot.setSnapshotIdentifier("day-" + days);
            snapshot.setClusterIdentifier("warehouse");
            snapshot.setSnapshotType("automated");
            snapshot.setStatus("available");
            snapshot.setSnapshotCreateTime(Instant.now().minus(Duration.ofDays(days)));
            snapshot.setCopiedToRegions(Set.of(COPIES));
            snapshots.put(snapshot.getSnapshotIdentifier(), snapshot);
            // Copied while the cluster kept its copies for 7 days, which is what counts once it copies no more.
            Snapshot copy = new Snapshot(snapshot);
            copy.setAutomatedSnapshotRetentionPeriod(7);
            copies.put(RedshiftService.regionalKey(COPIES, snapshot.getSnapshotIdentifier()), copy);
        }
    }

    /** No rollback brings back a snapshot or a copy that a shorter retention has removed. */
    @ParameterizedTest
    @CsvSource({"0, 30, true", "7, 30, true", ", 30, true", "30, 7, true", "30, 7, false", "7, 7, true"})
    void anUpdateThatIsRefusedHasRemovedNoSnapshot(Integer days, int copyDays, boolean keepsGrant) {
        assertRefused("InvalidPolicyFault", "The resource policy isn't valid.",
                () -> update("dc2.large", shortened(days, copyDays, keepsGrant) + REFUSED_POLICY));

        assertKept(ALL, ALL);
    }

    @ParameterizedTest
    @CsvSource({"7, 7, true", "7, 7, false", ", 7, true"})
    void anUpdateThatIsCarriedOutRemovesWhatIsOlderThanTheShorterRetention(Integer days, int copyDays,
                                                                          boolean keepsGrant) {
        update("dc2.large", shortened(days, copyDays, keepsGrant));

        assertKept(List.of("day-2"), List.of("day-2"));
        Cluster cluster = clusters.get("warehouse").orElseThrow();
        assertEquals(days == null ? 1 : days, cluster.getAutomatedSnapshotRetentionPeriod());
        assertEquals(copyDays, cluster.getSnapshotCopyRetentionPeriod());
        assertEquals(keepsGrant ? "former-grant" : null, cluster.getSnapshotCopyGrantName());
    }

    /** What the service refuses of the retention, and of a pause, is refused before the update changes anything. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ra3.large | 0 | 30 | false | InvalidParameterValue | \
            AutomatedSnapshotRetentionPeriod must be 1 to 35 days
            dc2.8xlarge | -1 | 30 | false | InvalidParameterValue | \
            AutomatedSnapshotRetentionPeriod must be 0 to 35 days
            dc2.8xlarge | 7 | 0 | false | InvalidRetentionPeriodFault | \
            RetentionPeriod must be between 1 and 35 days.
            dc2.8xlarge | 0 | 30 | true | InvalidClusterState | \
            Clusters with automated snapshots disabled cannot be paused
            """)
    void aRetentionThatIsRefusedChangesNothing(String nodeType, int days, int copyDays, boolean pauses, String code,
                                               String message) {
        assertRefused(code, message, () -> update(nodeType, shortened(days, copyDays, true)
                + (pauses ? ", \"ResourceAction\": \"pause-cluster\"" : "")));

        assertKept(ALL, ALL);
        assertEquals("dc2.large", clusters.get("warehouse").orElseThrow().getNodeType());
    }

    /** The copy to the former target is turned off only for a new one that can take its place. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            us-west-2 | missing | -1 | 400 | SnapshotCopyGrantNotFoundFault | Snapshot copy grant missing not found
            us-moon-1 | former-grant | -1 | 404 | UnknownSnapshotCopyRegionFault | \
            Unknown destination region: us-moon-1
            us-east-1 | former-grant | -1 | 404 | UnknownSnapshotCopyRegionFault | \
            The destination region must differ from the cluster's region: us-east-1
            eu-west-1 | | 0 | 400 | InvalidRetentionPeriodFault | \
            ManualSnapshotRetentionPeriod must be -1 or between 1 and 3653 days.
            """, quoteCharacter = '`')
    void aNewTargetThatIsRefusedLeavesTheSnapshotCopyOn(String region, String grant, int manualDays, int status,
                                                        String code, String message) {
        String target = """
                , "AutomatedSnapshotRetentionPeriod": 30, "DestinationRegion": "%s", "SnapshotCopyRetentionPeriod": 30,
                "ManualSnapshotRetentionPeriod": %d""".formatted(region, manualDays);

        assertRefused(code, status, message, () -> update("dc2.large", target
                + (grant == null ? "" : ", \"SnapshotCopyGrantName\": \"" + grant + "\"")));

        assertStillCopying();
    }

    /** The grant of the last stable state can be gone by the time the stack goes back to it. */
    @Test
    void aStackThatGoesBackToAGrantThatIsGoneLeavesTheSnapshotCopyOn() {
        JsonNode stable = template("dc2.large", shortened(30, 30, false) + """
                , "SnapshotCopyGrantName": "gone\"""");

        assertRefused("SnapshotCopyGrantNotFoundFault", "Snapshot copy grant gone not found", () -> provision(stable,
                ProvisionContexts.goingBack(TYPE, "warehouse", template("dc2.large", BEFORE), stable)));

        assertStillCopying();
    }

    private void assertStillCopying() {
        assertKept(ALL, ALL);
        Cluster cluster = clusters.get("warehouse").orElseThrow();
        assertEquals(COPIES, cluster.getSnapshotCopyDestinationRegion());
        assertEquals("former-grant", cluster.getSnapshotCopyGrantName());
        assertEquals(30, cluster.getSnapshotCopyRetentionPeriod());
    }

    private static String shortened(Integer days, int copyDays, boolean keepsGrant) {
        return (days == null ? "" : RETENTION.formatted(days)) + COPYING.formatted(copyDays)
                + (keepsGrant ? GRANT : "");
    }

    /** The snapshots there are after the next sweep of the copies, which is what removes those that are too old. */
    private void assertKept(List<String> ofTheCluster, List<String> inTheOtherRegion) {
        service.runSnapshotCopies(Instant.now());
        assertEquals(ofTheCluster, identifiers(snapshots));
        assertEquals(inTheOtherRegion, identifiers(copies));
    }

    private static List<String> identifiers(AccountAwareStorageBackend<Snapshot> stored) {
        return stored.scan(key -> true).stream().map(Snapshot::getSnapshotIdentifier).sorted().toList();
    }

    private void update(String nodeType, String properties) {
        provision(template(nodeType, properties),
                ProvisionContexts.standalone("warehouse", template("dc2.large", BEFORE)));
    }

    private void provision(JsonNode properties, ProvisionContext ctx) {
        StackResource r = ProvisionContexts.resource(TYPE, "Warehouse");
        r.setPhysicalId("warehouse");
        new RedshiftClusterCfnProvisioner(service, mock(CfnOperationCaller.class),
                new RedshiftResourcePolicies(service, null, regions, MAPPER, null), mock(RedshiftKeyAccess.class))
                .provision(r, properties, ctx);
    }

    private static JsonNode template(String nodeType, String properties) {
        return MAPPER.readTree("""
                {"ClusterIdentifier": "warehouse", "NodeType": "%s", "MasterUsername": "admin",
                 "ManageMasterPassword": true%s}""".formatted(nodeType, properties));
    }
}
