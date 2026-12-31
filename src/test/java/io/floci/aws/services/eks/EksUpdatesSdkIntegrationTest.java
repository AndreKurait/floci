package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.ClusterVersionInformation;
import software.amazon.awssdk.services.eks.model.InvalidParameterException;
import software.amazon.awssdk.services.eks.model.InvalidRequestException;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eks.model.Update;
import software.amazon.awssdk.services.eks.model.UpdateStatus;
import software.amazon.awssdk.services.eks.model.UpdateType;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ListUpdates, the version update, deletion protection and the VPC update through the AWS SDK's EKS client. */
@QuarkusTest
class EksUpdatesSdkIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    Ec2Service ec2Service;

    @Test
    void theClusterVersionGoesUpAndBackByOneThroughTheSdk() {
        // Catches: a version that isn't stored or shows Floci's own record of what the node runs, an upgrade made
        // twice by a repeated request, a rollback from the version the cluster was created with, and a version whose
        // number is too long for an int.
        String name = "version-sdk-" + UUID.randomUUID().toString().substring(0, 8);
        try (EksClient eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            eks.createCluster(r -> r.name(name).version("1.31").roleArn("arn:aws:iam::" + ACCOUNT + ":role/eks-role"));
            try {
                assertThrows(InvalidRequestException.class,
                        () -> eks.updateClusterVersion(r -> r.name(name).version("1.30")));
                for (String refused : List.of("1.33", "1.31", "latest", "1.99999999999")) {
                    assertThrows(InvalidParameterException.class,
                            () -> eks.updateClusterVersion(r -> r.name(name).version(refused)), refused);
                }
                assertThrows(ResourceNotFoundException.class,
                        () -> eks.updateClusterVersion(r -> r.name(name + "-missing").version("1.32")));
                given().contentType("application/json")
                        .body("{\"version\":\"1.32\",\"rollbackConfig\":{\"timeoutMinutes\":60}}")
                        .post("/clusters/" + name + "/updates").then().statusCode(400)
                        .body("__type", equalTo("InvalidParameterException"));

                Update up = eks.updateClusterVersion(
                        r -> r.name(name).version("1.32").clientRequestToken("up")).update();
                assertEquals(UpdateType.VERSION_UPDATE, up.type());
                assertEquals(UpdateStatus.IN_PROGRESS, up.status());
                assertEquals(UpdateStatus.SUCCESSFUL,
                        eks.describeUpdate(r -> r.name(name).updateId(up.id())).update().status());
                assertEquals(List.of("Version=1.32", "PlatformVersion=eks.1"), up.params().stream()
                        .map(param -> param.typeAsString() + "=" + param.value()).toList());
                assertEquals(up.id(), eks.updateClusterVersion(
                        r -> r.name(name).version("1.32").clientRequestToken("up")).update().id());
                given().get("/clusters/" + name).then().statusCode(200).body("cluster.version", equalTo("1.32"))
                        .body("cluster", not(hasKey("k3sVersion")));

                String back = given().contentType("application/json").body("{\"version\":\"1.31\"}")
                        .post("/clusters/" + name + "/updates").then().statusCode(200)
                        .body("update.type", equalTo("VersionRollback")).extract().path("update.id");
                assertEquals("1.31", eks.describeCluster(r -> r.name(name)).cluster().version());
                assertEquals(List.of(up.id(), back), eks.listUpdates(r -> r.name(name)).updateIds());
                assertEquals(back, eks.describeUpdate(r -> r.name(name).updateId(back)).update().id());
            } finally {
                eks.deleteCluster(r -> r.name(name));
            }
        }
    }

    @Test
    void theClusterVersionsAreListedThroughTheSdk() {
        // Catches: a date or a status the SDK can't read, and a filter that doesn't reach the catalog.
        try (EksClient eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            List<ClusterVersionInformation> versions = eks.describeClusterVersionsPaginator(
                    r -> r.includeAll(true).maxResults(3)).clusterVersions().stream().toList();
            assertEquals(EksClusterManager.SUPPORTED_K8S_VERSIONS.size(), versions.size());
            ClusterVersionInformation named = eks.describeClusterVersions(r -> r.clusterVersions("1.31"))
                    .clusterVersions().getFirst();
            assertEquals("1.31.5", named.kubernetesPatchVersion());
            assertEquals(Instant.parse("2025-11-26T00:00:00Z"), named.endOfStandardSupportDate());
            assertEquals(EksService.DEFAULT_K8S_VERSION, eks.describeClusterVersions(r -> r.defaultOnly(true))
                    .clusterVersions().getFirst().clusterVersion());
            assertThrows(InvalidParameterException.class,
                    () -> eks.describeClusterVersions(r -> r.versionStatus("OTHER")));
        }
    }

    @Test
    void listUpdatesAndTheVpcUpdateAndDeletionProtectionWorkThroughTheSdk() {
        ec2Service.ensureDefaultResources("us-east-1");
        String subnetA = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String subnetB = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String subnetC = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);
        String name = "updates-sdk-" + UUID.randomUUID().toString().substring(0, 8);
        try (EksClient eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
            eks.createCluster(r -> r.name(name).roleArn("arn:aws:iam::" + ACCOUNT + ":role/eks-role")
                    .deletionProtection(true)
                    .resourcesVpcConfig(v -> v.subnetIds(subnetA, subnetB)));
            try {
                assertEquals("AWS_MANAGED", eks.describeCluster(r -> r.name(name)).cluster()
                        .resourcesVpcConfig().controlPlaneEgressModeAsString());
                assertEquals(List.of(), eks.listUpdates(r -> r.name(name)).updateIds());

                InvalidRequestException refused = assertThrows(InvalidRequestException.class,
                        () -> eks.deleteCluster(r -> r.name(name)));
                assertTrue(refused.getMessage().contains("DeletionProtection"), refused.getMessage());

                String updateId = eks.updateClusterConfig(r -> r.name(name)
                        .resourcesVpcConfig(v -> v.subnetIds(subnetB, subnetC))).update().id();
                assertEquals(List.of(subnetB, subnetC),
                        eks.describeCluster(r -> r.name(name)).cluster().resourcesVpcConfig().subnetIds());
                assertEquals(UpdateType.VPC_CONFIG_UPDATE, eks.describeUpdate(r -> r.name(name).updateId(updateId))
                        .update().type());
                assertEquals(List.of(updateId), eks.listUpdates(r -> r.name(name)).updateIds());

                assertThrows(ResourceNotFoundException.class,
                        () -> eks.listUpdates(r -> r.name(name).nodegroupName("no-such-nodegroup")));
                ResourceNotFoundException missing = assertThrows(ResourceNotFoundException.class,
                        () -> eks.listUpdates(r -> r.name(name + "-missing")));
                assertTrue(missing.getMessage().contains("No cluster found for name: " + name + "-missing."),
                        missing.getMessage());
            } finally {
                eks.updateClusterConfig(r -> r.name(name).deletionProtection(false));
                eks.deleteCluster(r -> r.name(name));
            }
        }
    }
}
