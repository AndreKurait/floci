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

import java.net.URI;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A stack's ClusterVersion reaches the cluster: a cluster no template gave a version describes with version 1.0,
 * the one version Redshift offers, a template's version is the one DescribeClusters reports, and an update that
 * changes it shows the new version while an update that leaves it out keeps the cluster's version.
 */
@QuarkusTest
class RedshiftClusterVersionCfnIntegrationTest {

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
    void aClusterNoTemplateGaveAVersionDescribesWithVersionOne() {
        // Catches: DescribeClusters answering with no ClusterVersion, which the recorded answers always carry.
        String stack = "rs-version-default-cfn-it";
        String cluster = "rs-version-default-cluster";
        try (RedshiftClient client = client()) {
            createOrUpdateStack(stack, "CreateStack", template(cluster, null));
            try {
                assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals("1.0", version(client, cluster));
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    @Test
    void aTemplateVersionIsStoredAnUpdateChangesItAndLeavingItOutKeepsIt() {
        // Catches: a stack that names a ClusterVersion describing with the default, or an update that changes the
        // version while DescribeClusters keeps reporting the earlier one.
        String stack = "rs-version-cfn-it";
        String cluster = "rs-version-cfn-cluster";
        try (RedshiftClient client = client()) {
            createOrUpdateStack(stack, "CreateStack", template(cluster, "1.0"));
            try {
                assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals("1.0", version(client, cluster));

                createOrUpdateStack(stack, "UpdateStack", template(cluster, "1.1"));
                assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals("1.1", version(client, cluster));

                createOrUpdateStack(stack, "UpdateStack", template(cluster, null));
                assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, AUTH).status());
                assertEquals("1.1", version(client, cluster));
            } finally {
                CfnStackWaits.deleteStack(stack, AUTH);
            }
        }
    }

    private static String version(RedshiftClient client, String identifier) {
        return client.describeClusters(request -> request.clusterIdentifier(identifier))
                .clusters().getFirst().clusterVersion();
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

    private static String template(String identifier, String clusterVersion) {
        String version = clusterVersion == null ? "" : "\"ClusterVersion\":\"" + clusterVersion + "\",";
        return """
                {"Resources":{"Warehouse":{"Type":"AWS::Redshift::Cluster","Properties":{
                  "ClusterIdentifier":"%s","NodeType":"ra3.large","DBName":"dev",
                  %s"MasterUsername":"admin","MasterUserPassword":"Original123"}}}}
                """.formatted(identifier, version);
    }
}
