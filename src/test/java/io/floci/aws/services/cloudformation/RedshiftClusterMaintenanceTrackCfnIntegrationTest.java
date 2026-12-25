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
 * A stack's MaintenanceTrackName reaches the cluster: the track a template names is the one the
 * cluster describes with, a cluster no template puts on a track is on the current track, an update
 * that drops the property moves the cluster back to the current track, and a track Redshift does
 * not offer fails the stack with no cluster created.
 */
@QuarkusTest
class RedshiftClusterMaintenanceTrackCfnIntegrationTest {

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
    void aTemplateTrackIsStoredAndDroppingItReturnsTheClusterToCurrent() {
        // Catches: a stack that names a track leaving the cluster on current, or an update that drops the
        // property leaving the cluster on the track the earlier template chose.
        String stack = "rs-track-cfn-it";
        String cluster = "rs-track-cfn-cluster";
        try (RedshiftClient client = client()) {
            createOrUpdateStack(stack, "CreateStack", template(cluster, "\"MaintenanceTrackName\":\"trailing\","));
            try {
                assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals("trailing", track(client, cluster));

                createOrUpdateStack(stack, "UpdateStack", template(cluster, ""));
                assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals("current", track(client, cluster));
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    @Test
    void aClusterNoTemplateGaveATrackIsOnCurrent() {
        // Catches: a cluster describing with no track, when AWS puts a cluster given none on current.
        String stack = "rs-track-default-cfn-it";
        String cluster = "rs-track-default-cluster";
        try (RedshiftClient client = client()) {
            createOrUpdateStack(stack, "CreateStack", template(cluster, ""));
            try {
                assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals("current", track(client, cluster));
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    @Test
    void aTrackRedshiftDoesNotOfferFailsTheStackAndCreatesNoCluster() {
        // Catches: an unknown track accepted and ignored, creating the cluster on current, when the Redshift
        // API refuses it with InvalidClusterTrack.
        String stack = "rs-track-refused-cfn-it";
        String cluster = "rs-track-refused-cluster";
        createOrUpdateStack(stack, "CreateStack", template(cluster, "\"MaintenanceTrackName\":\"nosuch\","));
        try (RedshiftClient client = client()) {
            try {
                assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertTrue(CfnStackWaits.failedResourceReason(stack, AUTH).contains("nosuch"));
                RedshiftException gone = assertThrows(RedshiftException.class,
                        () -> client.describeClusters(request -> request.clusterIdentifier(cluster)));
                assertEquals("ClusterNotFound", gone.awsErrorDetails().errorCode());
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    private static String track(RedshiftClient client, String identifier) {
        return client.describeClusters(request -> request.clusterIdentifier(identifier))
                .clusters().getFirst().maintenanceTrackName();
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

    private static String template(String identifier, String extraProperties) {
        return """
                {"Resources":{"Warehouse":{"Type":"AWS::Redshift::Cluster","Properties":{
                  "ClusterIdentifier":"%s","NodeType":"ra3.large","DBName":"dev","ClusterType":"single-node",
                  %s"MasterUsername":"admin","MasterUserPassword":"Original123"}}}}
                """.formatted(identifier, extraProperties);
    }
}
