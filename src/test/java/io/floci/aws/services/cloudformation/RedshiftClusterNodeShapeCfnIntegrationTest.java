package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.RedshiftException;

import java.net.URI;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A stack's ClusterType and NumberOfNodes reach the cluster: the count a template gives is the one the
 * cluster describes with, an update that changes it shows the new count, a cluster no template gave a count
 * describes with one node, and a type and count that Redshift refuses fail the stack with no cluster created.
 */
@QuarkusTest
class RedshiftClusterNodeShapeCfnIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261024/us-east-1/cloudformation/aws4_request";

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @TestHTTPResource
    URI endpoint;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void prepareRuntime() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenAnswer(invocation -> new RedshiftContainerHandle("mock-container",
                            invocation.getArgument(1), "localhost", 5432));
        });
    }

    @Test
    void aTemplateNodeCountIsStoredAndAnUpdateChangesIt() {
        // Catches: a stack that names a node count describing with one node, or an update that changes the
        // count while DescribeClusters keeps reporting the earlier one.
        String stack = "rs-nodes-cfn-it";
        String cluster = "rs-nodes-cfn-cluster";
        try (RedshiftClient client = client()) {
            createOrUpdateStack(stack, "CreateStack", template(cluster, "multi-node", "3"));
            try {
                assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals(3, nodes(client, cluster));

                createOrUpdateStack(stack, "UpdateStack", template(cluster, "multi-node", "5"));
                assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals(5, nodes(client, cluster));
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    @Test
    void aSingleNodeClusterNoTemplateGaveACountHasOneNode() {
        // Catches: a cluster describing with no NumberOfNodes, when a single-node cluster reports 1.
        String stack = "rs-nodes-default-cfn-it";
        String cluster = "rs-nodes-default-cluster";
        try (RedshiftClient client = client()) {
            createOrUpdateStack(stack, "CreateStack", template(cluster, "single-node", null));
            try {
                assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals(1, nodes(client, cluster));
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    @Test
    void aShapeRedshiftRefusesFailsTheStackAndCreatesNoCluster() {
        // Catches: a multi-node cluster of one node accepted and created, when the Redshift API refuses the
        // shape with InvalidParameterValue.
        String stack = "rs-nodes-refused-cfn-it";
        String cluster = "rs-nodes-refused-cluster";
        createOrUpdateStack(stack, "CreateStack", template(cluster, "multi-node", "1"));
        try (RedshiftClient client = client()) {
            try {
                assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertTrue(CfnStackWaits.failedResourceReason(stack, AUTH)
                        .contains("must be greater than or equal to 2"));
                RedshiftException gone = assertThrows(RedshiftException.class,
                        () -> client.describeClusters(request -> request.clusterIdentifier(cluster)));
                assertEquals("ClusterNotFound", gone.awsErrorDetails().errorCode());
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    private static int nodes(RedshiftClient client, String identifier) {
        return client.describeClusters(request -> request.clusterIdentifier(identifier))
                .clusters().getFirst().numberOfNodes();
    }

    private RedshiftClient client() {
        return RedshiftClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static void createOrUpdateStack(String stack, String action, String template) {
        given().contentType("application/x-www-form-urlencoded").header("Authorization", AUTH)
                .formParam("Action", action).formParam("StackName", stack).formParam("TemplateBody", template)
                .post("/").then().statusCode(200);
    }

    private static String template(String identifier, String clusterType, String nodeCount) {
        String nodes = nodeCount == null ? "" : "\"NumberOfNodes\":" + nodeCount + ",";
        return """
                {"Resources":{"Warehouse":{"Type":"AWS::Redshift::Cluster","Properties":{
                  "ClusterIdentifier":"%s","NodeType":"ra3.large","DBName":"dev","ClusterType":"%s",
                  %s"MasterUsername":"admin","MasterUserPassword":"Original123"}}}}
                """.formatted(identifier, clusterType, nodes);
    }
}
