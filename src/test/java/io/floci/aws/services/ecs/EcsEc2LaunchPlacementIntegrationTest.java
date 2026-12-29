package io.floci.aws.services.ecs;

import io.floci.aws.services.ec2.InstanceIdentitySignature;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * EC2 launch type placement as real ECS does it: a task with no launch type and no capacity
 * provider strategy (on a cluster without a default strategy) is an EC2 task; an EC2 task is
 * placed on a registered ACTIVE container instance and carries its ARN and Availability Zone; with
 * no container instance there is nowhere to place it and RunTask fails; and a container instance
 * is the EC2 instance its agent's instance identity document names, which the document's signature
 * shows to be one of the caller's.
 */
@QuarkusTest
class EcsEc2LaunchPlacementIntegrationTest {

    private static final String TARGET_PREFIX = "AmazonEC2ContainerServiceV20141113.";
    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    InstanceIdentitySignature signatures;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static RequestSpecification ecs(String action) {
        return given().contentType(CONTENT_TYPE).header("X-Amz-Target", TARGET_PREFIX + action);
    }

    private static String newCluster(String prefix) {
        String cluster = prefix + "-" + Long.toString(System.nanoTime(), 36);
        ecs("CreateCluster").body("{\"clusterName\": \"" + cluster + "\"}").when().post("/").then().statusCode(200);
        ecs("RegisterTaskDefinition").body("""
                {"family": "%s", "networkMode": "bridge",
                 "containerDefinitions": [{"name": "app", "image": "public.ecr.aws/amazonlinux/amazonlinux:2",
                                           "memory": 128, "essential": true}]}
                """.formatted(cluster)).when().post("/").then().statusCode(200);
        return cluster;
    }

    private String launchInstance(String account, String zone) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            String id = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023").instanceType("m5.large")
                    .minCount(1).maxCount(1).placement(placement -> placement.availabilityZone(zone)))
                    .instances().getFirst().instanceId();
            cleanup.register(() -> {
                try (Ec2Client own = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
                    own.terminateInstances(request -> request.instanceIds(id));
                }
            });
            return id;
        }
    }

    private static String document(String account, String instanceId, String zone) {
        return ("{\"accountId\":\"%s\",\"availabilityZone\":\"%s\",\"instanceId\":\"%s\",\"instanceType\":\"m5.large\","
                + "\"privateIp\":\"10.0.1.5\",\"region\":\"us-east-1\"}").formatted(account, zone, instanceId);
    }

    private static ValidatableResponse register(String cluster, String document, String signature) {
        return ecs("RegisterContainerInstance").body(Map.of("cluster", cluster, "instanceIdentityDocument", document,
                        "instanceIdentityDocumentSignature", signature))
            .when().post("/").then();
    }

    private String registerInstance(String cluster, String instanceId, String zone) {
        String document = document(ACCOUNT, instanceId, zone);
        return register(cluster, document, signatures.of(document)).statusCode(200)
            .body("containerInstance.ec2InstanceId", equalTo(instanceId))
            .extract().path("containerInstance.containerInstanceArn");
    }

    @Test
    void containerInstanceIsTheEc2InstanceItsIdentityDocumentNames() {
        String cluster = newCluster("ci-identity");
        String instance = launchInstance(ACCOUNT, "us-east-1b");
        String arn = registerInstance(cluster, instance, "us-east-1b");
        ecs("DescribeContainerInstances")
            .body("{\"cluster\": \"" + cluster + "\", \"containerInstances\": [\"" + arn + "\"]}")
        .when().post("/")
        .then().statusCode(200)
            .body("containerInstances[0].ec2InstanceId", equalTo(instance));
    }

    @Test
    void registrationRefusesAnInstanceTheDocumentDoesNotProve() {
        String cluster = newCluster("ci-forged");
        String mine = launchInstance(ACCOUNT, "us-east-1a");
        String other = launchInstance(ACCOUNT, "us-east-1a");
        String foreign = launchInstance("444455556666", "us-east-1a");
        String signed = document(ACCOUNT, mine, "us-east-1a");
        String foreignDocument = document("444455556666", foreign, "us-east-1a");

        register(cluster, document(ACCOUNT, other, "us-east-1a"), signatures.of(signed)).statusCode(400)
            .body("__type", containsString("InvalidParameterException"));
        ecs("RegisterContainerInstance").body(Map.of("cluster", cluster, "instanceIdentityDocument", signed))
        .when().post("/").then().statusCode(400)
            .body("__type", containsString("InvalidParameterException"));
        register(cluster, foreignDocument, signatures.of(foreignDocument)).statusCode(400)
            .body("__type", containsString("ClientException"));

        ecs("ListContainerInstances").body("{\"cluster\": \"" + cluster + "\"}")
        .when().post("/")
        .then().statusCode(200)
            .body("containerInstanceArns", hasSize(0));
    }

    /** Its tasks then get no EC2 instance's VPC, address or metadata, as all of them are looked up by this ID. */
    @Test
    void aRegistrationWithoutADocumentIsOnNoEc2InstanceWhateverElseItNames() {
        String cluster = newCluster("ci-none");
        String instance = launchInstance(ACCOUNT, "us-east-1a");
        String registered = registerInstance(cluster, instance, "us-east-1a");

        for (Map<String, Object> naming : List.<Map<String, Object>>of(
                Map.of("ec2InstanceId", instance),
                Map.of("attributes", List.of(Map.of("name", "ecs.instance-id", "value", instance))),
                Map.of("containerInstanceArn", registered))) {
            Map<String, Object> request = new HashMap<>(naming);
            request.put("cluster", cluster);
            String id = ecs("RegisterContainerInstance").body(request).when().post("/").then().statusCode(200)
                .extract().path("containerInstance.ec2InstanceId");
            try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
                Ec2Exception none = assertThrows(Ec2Exception.class,
                        () -> ec2.describeInstances(describe -> describe.instanceIds(id)), id);
                assertEquals("InvalidInstanceID.Malformed", none.awsErrorDetails().errorCode());
            }
        }
    }

    @Test
    void runTaskWithoutLaunchTypeIsPlacedOnARegisteredContainerInstanceAsEc2() {
        String cluster = newCluster("ec2-default");
        String arn = registerInstance(cluster, launchInstance(ACCOUNT, "us-east-1c"), "us-east-1c");
        ecs("RunTask").body("{\"cluster\": \"" + cluster + "\", \"taskDefinition\": \"" + cluster + "\"}")
        .when().post("/")
        .then().statusCode(200)
            .body("tasks[0].launchType", equalTo("EC2"))
            .body("tasks[0].containerInstanceArn", equalTo(arn))
            .body("tasks[0].availabilityZone", equalTo("us-east-1c"));
    }

    @Test
    void ec2RunTaskWithNoContainerInstanceHasNowhereToRun() {
        String cluster = newCluster("ec2-empty");
        ecs("RunTask").body("{\"cluster\": \"" + cluster + "\", \"taskDefinition\": \"" + cluster
                + "\", \"launchType\": \"EC2\"}")
        .when().post("/")
        .then().statusCode(400)
            .body("__type", containsString("InvalidParameterException"))
            .body("message", containsString("No Container Instances were found in your cluster"));
    }

    @Test
    void createServiceWithoutLaunchTypeIsAnEc2Service() {
        String cluster = newCluster("ec2-service");
        registerInstance(cluster, launchInstance(ACCOUNT, "us-east-1a"), "us-east-1a");
        ecs("CreateService").body("""
                {"cluster": "%s", "serviceName": "svc", "taskDefinition": "%s", "desiredCount": 0}
                """.formatted(cluster, cluster))
        .when().post("/")
        .then().statusCode(200)
            .body("service.launchType", equalTo("EC2"));
    }
}
