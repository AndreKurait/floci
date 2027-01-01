package io.floci.aws.services.redshift;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RedshiftContainerMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.ClusterNotFoundException;
import software.amazon.awssdk.services.redshift.model.DescribeResizeResponse;
import software.amazon.awssdk.services.redshift.model.InvalidClusterStateException;
import software.amazon.awssdk.services.redshift.model.RedshiftException;
import software.amazon.awssdk.services.redshift.model.ResizeNotFoundException;
import software.amazon.awssdk.services.redshift.model.Snapshot;
import software.amazon.awssdk.services.redshift.model.UnsupportedOptionException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@QuarkusTest
class RedshiftResizeIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @Test
    void sdkRoundTripsResizeDescribeCancelAndAwsErrors() {
        String identifier = "resize-" + UUID.randomUUID().toString().substring(0, 8);
        RedshiftContainerHandle handle = new RedshiftContainerHandle("original", identifier, "localhost", 5432);
        when(containers.start(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(handle);
        when(containers.resume(anyString(), anyString(), anyString(), anyString())).thenReturn(handle);

        try (RedshiftClient client = AwsTestClients.create(
                RedshiftClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            Cluster created = createCluster(client, identifier, "dc2.large", 2);
            try {
                assertEquals(2, created.numberOfNodes());
                assertEquals(2, client.describeClusters(request -> request.clusterIdentifier(identifier))
                        .clusters().getFirst().numberOfNodes());

                assertEquals(404, assertThrows(ResizeNotFoundException.class,
                        () -> client.describeResize(request -> request.clusterIdentifier(identifier))).statusCode());
                assertEquals(404, assertThrows(ResizeNotFoundException.class,
                        () -> client.cancelResize(request -> request.clusterIdentifier(identifier))).statusCode());

                Cluster elastic = client.resizeCluster(request -> request
                        .clusterIdentifier(identifier)
                        .nodeType("ra3.4xlarge")
                        .numberOfNodes(4)).cluster();
                assertEquals("available", elastic.clusterStatus());
                assertEquals("ra3.4xlarge", elastic.nodeType());
                assertEquals(4, elastic.numberOfNodes());

                Cluster described = client.describeClusters(request -> request.clusterIdentifier(identifier))
                        .clusters().getFirst();
                assertEquals("ra3.4xlarge", described.nodeType());
                assertEquals(4, described.numberOfNodes());

                DescribeResizeResponse elasticStatus = client.describeResize(
                        request -> request.clusterIdentifier(identifier));
                assertEquals("SUCCEEDED", elasticStatus.status());
                assertEquals("ElasticResize", elasticStatus.resizeType());
                assertEquals("ra3.4xlarge", elasticStatus.targetNodeType());
                assertEquals(4, elasticStatus.targetNumberOfNodes());
                assertEquals("multi-node", elasticStatus.targetClusterType());
                assertEquals(100.0, elasticStatus.dataTransferProgressPercent());

                Cluster classic = client.resizeCluster(request -> request
                        .clusterIdentifier(identifier)
                        .clusterType("single-node")
                        .nodeType("dc2.large")
                        .classic(true)).cluster();
                assertEquals("dc2.large", classic.nodeType());
                assertEquals(1, classic.numberOfNodes());

                DescribeResizeResponse classicStatus = client.describeResize(
                        request -> request.clusterIdentifier(identifier));
                assertEquals("SUCCEEDED", classicStatus.status());
                assertEquals("ClassicResize", classicStatus.resizeType());
                assertEquals("single-node", classicStatus.targetClusterType());
                assertEquals(1, classicStatus.targetNumberOfNodes());

                assertEquals(400, assertThrows(InvalidClusterStateException.class,
                        () -> client.cancelResize(request -> request.clusterIdentifier(identifier))).statusCode());

                client.pauseCluster(request -> request.clusterIdentifier(identifier));
                assertEquals(400, assertThrows(InvalidClusterStateException.class,
                        () -> client.resizeCluster(request -> request
                                .clusterIdentifier(identifier)
                                .nodeType("dc2.8xlarge"))).statusCode());

                client.resumeCluster(request -> request.clusterIdentifier(identifier));
                Cluster modified = client.modifyCluster(request -> request
                        .clusterIdentifier(identifier)
                        .clusterType("multi-node")
                        .numberOfNodes(3)).cluster();
                assertEquals(3, modified.numberOfNodes());
                DescribeResizeResponse modifiedStatus = client.describeResize(
                        request -> request.clusterIdentifier(identifier));
                assertEquals("SUCCEEDED", modifiedStatus.status());
                assertEquals("ClassicResize", modifiedStatus.resizeType());
                assertEquals(3, modifiedStatus.targetNumberOfNodes());
                assertEquals("multi-node", modifiedStatus.targetClusterType());

                assertEquals(400, assertThrows(UnsupportedOptionException.class,
                        () -> client.resizeCluster(request -> request
                                .clusterIdentifier(identifier)
                                .clusterType("single-node")
                                .numberOfNodes(2))).statusCode());
                assertEquals(400, assertThrows(RedshiftException.class,
                        () -> client.modifyCluster(request -> request
                                .clusterIdentifier(identifier)
                                .clusterType("single-node")
                                .numberOfNodes(2))).statusCode());
            } finally {
                client.deleteCluster(request -> request.clusterIdentifier(identifier).skipFinalClusterSnapshot(true));
            }

            assertEquals(404, assertThrows(ClusterNotFoundException.class,
                    () -> client.resizeCluster(request -> request
                            .clusterIdentifier(identifier)
                            .nodeType("dc2.8xlarge"))).statusCode());
            assertEquals(404, assertThrows(ClusterNotFoundException.class,
                    () -> client.describeResize(request -> request.clusterIdentifier(identifier))).statusCode());
            assertEquals(404, assertThrows(ClusterNotFoundException.class,
                    () -> client.cancelResize(request -> request.clusterIdentifier(identifier))).statusCode());

            assertEquals(400, assertThrows(RedshiftException.class,
                    () -> client.createCluster(request -> request
                            .clusterIdentifier(identifier + "-bad")
                            .clusterType("bad-type")
                            .nodeType("dc2.large")
                            .masterUsername("admin")
                            .masterUserPassword("Secret123"))).statusCode());
            assertEquals(400, assertThrows(RedshiftException.class,
                    () -> client.createCluster(request -> request
                            .clusterIdentifier(identifier + "-bad")
                            .clusterType("single-node")
                            .numberOfNodes(2)
                            .nodeType("dc2.large")
                            .masterUsername("admin")
                            .masterUserPassword("Secret123"))).statusCode());
            assertEquals(400, assertThrows(RedshiftException.class,
                    () -> createCluster(client, identifier + "-bad", "dc2.large", 1)).statusCode());

            // A multi-node cluster has to say how many nodes it has.
            assertEquals(400, assertThrows(RedshiftException.class,
                    () -> client.createCluster(request -> request
                            .clusterIdentifier(identifier + "-bad")
                            .clusterType("multi-node")
                            .nodeType("dc2.large")
                            .masterUsername("admin")
                            .masterUserPassword("Secret123"))).statusCode());
        }
    }

    @Test
    void sdkSnapshotResponsesReturnNumberOfNodes() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String clusterId = "snap-nodes-" + suffix;
        String snapshotId = "snap-" + suffix;
        RedshiftContainerMocks.startWithoutDocker(containers);
        RedshiftContainerMocks.writeSnapshotDumps(containers, "CREATE TABLE t (id integer);");

        try (RedshiftClient client = AwsTestClients.create(
                RedshiftClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            createCluster(client, clusterId, "dc2.large", 3);
            try {
                Snapshot created = client.createClusterSnapshot(request -> request
                        .clusterIdentifier(clusterId)
                        .snapshotIdentifier(snapshotId)).snapshot();
                boolean snapshotDeleted = false;
                try {
                    assertEquals(3, created.numberOfNodes());

                    Snapshot described = client.describeClusterSnapshots(request -> request
                            .snapshotIdentifier(snapshotId)).snapshots().getFirst();
                    assertEquals(3, described.numberOfNodes());

                    Snapshot modified = client.modifyClusterSnapshot(request -> request
                            .snapshotIdentifier(snapshotId)
                            .manualSnapshotRetentionPeriod(7)).snapshot();
                    assertEquals(3, modified.numberOfNodes());

                    Snapshot authorized = client.authorizeSnapshotAccess(request -> request
                            .snapshotIdentifier(snapshotId)
                            .accountWithRestoreAccess("222222222222")).snapshot();
                    assertEquals(3, authorized.numberOfNodes());

                    Snapshot revoked = client.revokeSnapshotAccess(request -> request
                            .snapshotIdentifier(snapshotId)
                            .accountWithRestoreAccess("222222222222")).snapshot();
                    assertEquals(3, revoked.numberOfNodes());

                    Snapshot deleted = client.deleteClusterSnapshot(request -> request
                            .snapshotIdentifier(snapshotId)).snapshot();
                    snapshotDeleted = true;
                    assertEquals(3, deleted.numberOfNodes());
                } finally {
                    if (!snapshotDeleted) {
                        client.deleteClusterSnapshot(request -> request.snapshotIdentifier(snapshotId));
                    }
                }
            } finally {
                client.deleteCluster(request -> request.clusterIdentifier(clusterId).skipFinalClusterSnapshot(true));
            }
        }
    }

    @Test
    void aRestoreWithoutANodeTypeUsesTheOneOfTheSnapshot() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String source = "node-type-" + suffix;
        String restored = "restored-" + suffix;
        String snapshotId = "node-type-snap-" + suffix;
        RedshiftContainerMocks.startWithoutDocker(containers);
        RedshiftContainerMocks.writeSnapshotDumps(containers, "CREATE TABLE t (id integer);");

        try (RedshiftClient client = AwsTestClients.create(
                RedshiftClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            createCluster(client, source, "ra3.xlplus", 2);
            client.createClusterSnapshot(request -> request.clusterIdentifier(source).snapshotIdentifier(snapshotId));
            client.deleteCluster(request -> request.clusterIdentifier(source).skipFinalClusterSnapshot(true));
            try {
                assertEquals("ra3.xlplus", client.describeClusterSnapshots(request -> request
                        .snapshotIdentifier(snapshotId)).snapshots().getFirst().nodeType());

                client.restoreFromClusterSnapshot(request -> request
                        .clusterIdentifier(restored).snapshotIdentifier(snapshotId));
                try {
                    Cluster cluster = client.describeClusters(request -> request.clusterIdentifier(restored))
                            .clusters().getFirst();
                    assertEquals("ra3.xlplus", cluster.nodeType());
                    assertEquals(2, cluster.numberOfNodes());
                } finally {
                    client.deleteCluster(request -> request.clusterIdentifier(restored).skipFinalClusterSnapshot(true));
                }
            } finally {
                client.deleteClusterSnapshot(request -> request.snapshotIdentifier(snapshotId));
            }
        }
    }

    private static Cluster createCluster(RedshiftClient client, String identifier, String nodeType, int nodes) {
        return client.createCluster(request -> request
                .clusterIdentifier(identifier)
                .clusterType("multi-node")
                .numberOfNodes(nodes)
                .nodeType(nodeType)
                .masterUsername("admin")
                .masterUserPassword("Secret123")).cluster();
    }
}
