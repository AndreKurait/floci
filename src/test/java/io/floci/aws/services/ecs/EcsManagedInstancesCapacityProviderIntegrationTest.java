package io.floci.aws.services.ecs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * A Managed Instances capacity provider: the cluster it belongs to and its {@code managedInstancesProvider}
 * are stored and returned, and an update lays its members over what the provider was created with.
 */
@QuarkusTest
class EcsManagedInstancesCapacityProviderIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "AmazonEC2ContainerServiceV20141113.";
    private static final String REGION = "us-east-1";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/ecs-infrastructure";
    private static final String PROFILE_ARN = "arn:aws:iam::000000000000:instance-profile/ecs-instance";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static RequestSpecification ecs(String action) {
        return given()
                .contentType(CONTENT_TYPE)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260215/" + REGION
                        + "/ecs/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", TARGET_PREFIX + action);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static void createCluster(String name) {
        ecs("CreateCluster").body("{\"clusterName\": \"" + name + "\"}")
        .when().post("/")
        .then().statusCode(200);
    }

    private static String managedInstancesProvider(String propagateTags) {
        return """
                {"infrastructureRoleArn": "%s",
                 "propagateTags": "%s",
                 "instanceLaunchTemplate": {
                   "ec2InstanceProfileArn": "%s",
                   "capacityOptionType": "SPOT",
                   "networkConfiguration": {"subnets": ["subnet-1"]}}}
                """.formatted(ROLE_ARN, propagateTags, PROFILE_ARN);
    }

    @Test
    void aManagedInstancesProviderIsStoredWithItsClusterAndReturnedByDescribe() {
        String suffix = suffix();
        String cluster = "mi-cluster-" + suffix;
        String name = "mi-provider-" + suffix;
        createCluster(cluster);

        ecs("CreateCapacityProvider")
            .body("{\"name\": \"%s\", \"cluster\": \"%s\", \"managedInstancesProvider\": %s}"
                    .formatted(name, cluster, managedInstancesProvider("CAPACITY_PROVIDER")))
        .when().post("/")
        .then().statusCode(200)
            .body("capacityProvider.type", equalTo("MANAGED_INSTANCES"))
            .body("capacityProvider.cluster", equalTo(cluster))
            .body("capacityProvider.managedInstancesProvider.infrastructureRoleArn", equalTo(ROLE_ARN))
            .body("capacityProvider.managedInstancesProvider.propagateTags", equalTo("CAPACITY_PROVIDER"));

        ecs("DescribeCapacityProviders").body("{\"capacityProviders\": [\"" + name + "\"]}")
        .when().post("/")
        .then().statusCode(200)
            .body("capacityProviders.type", contains("MANAGED_INSTANCES"))
            .body("capacityProviders.cluster", contains(cluster))
            .body("capacityProviders[0].managedInstancesProvider.instanceLaunchTemplate.capacityOptionType",
                    equalTo("SPOT"))
            .body("capacityProviders[0].managedInstancesProvider.instanceLaunchTemplate"
                    + ".networkConfiguration.subnets", contains("subnet-1"));
    }

    @Test
    void aClusterThatDoesNotExistIsRefused() {
        String name = "mi-nocluster-" + suffix();

        ecs("CreateCapacityProvider")
            .body("{\"name\": \"%s\", \"cluster\": \"no-such-cluster-%s\", \"managedInstancesProvider\": %s}"
                    .formatted(name, suffix(), managedInstancesProvider("NONE")))
        .when().post("/")
        .then().statusCode(400)
            .body("__type", equalTo("ClusterNotFoundException"));

        ecs("DescribeCapacityProviders").body("{\"capacityProviders\": [\"" + name + "\"]}")
        .when().post("/")
        .then().statusCode(200)
            .body("capacityProviders.size()", equalTo(0))
            .body("failures[0].reason", equalTo("MISSING"));
    }

    @Test
    void anUpdateLaysItsMembersOverTheStoredOnesAndKeepsWhatItCannotChange() {
        String suffix = suffix();
        String cluster = "mi-upd-cluster-" + suffix;
        String name = "mi-upd-provider-" + suffix;
        createCluster(cluster);
        ecs("CreateCapacityProvider")
            .body("{\"name\": \"%s\", \"cluster\": \"%s\", \"managedInstancesProvider\": %s}"
                    .formatted(name, cluster, managedInstancesProvider("CAPACITY_PROVIDER")))
        .when().post("/")
        .then().statusCode(200);

        ecs("UpdateCapacityProvider")
            .body("""
                {"name": "%s", "managedInstancesProvider": {
                  "infrastructureRoleArn": "%s", "propagateTags": "NONE",
                  "instanceLaunchTemplate": {
                    "ec2InstanceProfileArn": "%s",
                    "networkConfiguration": {"subnets": ["subnet-2"]}}}}
                """.formatted(name, ROLE_ARN, PROFILE_ARN))
        .when().post("/")
        .then().statusCode(200)
            .body("capacityProvider.updateStatus", equalTo("UPDATE_COMPLETE"))
            .body("capacityProvider.cluster", equalTo(cluster));

        ecs("DescribeCapacityProviders").body("{\"capacityProviders\": [\"" + name + "\"]}")
        .when().post("/")
        .then().statusCode(200)
            .body("capacityProviders[0].type", equalTo("MANAGED_INSTANCES"))
            .body("capacityProviders[0].managedInstancesProvider.propagateTags", equalTo("NONE"))
            .body("capacityProviders[0].managedInstancesProvider.instanceLaunchTemplate.capacityOptionType",
                    equalTo("SPOT"))
            .body("capacityProviders[0].managedInstancesProvider.instanceLaunchTemplate"
                    + ".networkConfiguration.subnets", contains("subnet-2"));
    }

    @Test
    void aProviderWithAnAutoScalingGroupStaysAnEc2AutoScalingOneWithoutACluster() {
        String name = "mi-asg-" + suffix();

        ecs("CreateCapacityProvider")
            .body("""
                {"name": "%s", "autoScalingGroupProvider": {"autoScalingGroupArn":
                 "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-%s"}}
                """.formatted(name, name))
        .when().post("/")
        .then().statusCode(200)
            .body("capacityProvider.type", equalTo("EC2_AUTOSCALING"))
            .body("capacityProvider.cluster", nullValue())
            .body("capacityProvider.managedInstancesProvider", nullValue());
    }
}
