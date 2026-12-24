package io.floci.aws.services.ec2;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The generator's own thread serves no account, so it delivers each flow log in the account and Region it is of. */
@QuarkusTest
class FlowLogAccountDeliveryIntegrationTest {

    private static final String ACCOUNT = "661100000620";
    private static final String REGION = "eu-west-1";
    private static final String EC2 = auth(ACCOUNT, REGION, "ec2");

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    FlowLogService flowLogs;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aFlowLogOfAnyAccountGoesOnBeingDelivered() throws InterruptedException {
        int port = baseUri.getPort();
        String bucket = EnforcementFixtures.uniqueName("flow-account-");
        String s3 = auth(ACCOUNT, REGION, "s3");
        given().port(port).header("Authorization", s3).body("<CreateBucketConfiguration><LocationConstraint>" + REGION
                + "</LocationConstraint></CreateBucketConfiguration>").put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(port, s3, bucket));
        XmlPath instance = query(port, EC2, "RunInstances", "ImageId", "ami-0abcdef1234567891", "InstanceType",
                "t3.micro", "MinCount", "1", "MaxCount", "1").statusCode(200).extract().xmlPath();
        String instanceId = instance.getString("RunInstancesResponse.instancesSet.item.instanceId");
        cleanup.register(() -> query(port, EC2, "TerminateInstances", "InstanceId.1", instanceId).statusCode(200));
        String flowLog = query(port, EC2, "CreateFlowLogs", "ResourceType", "VPC", "ResourceId.1",
                instance.getString("RunInstancesResponse.instancesSet.item.vpcId"), "TrafficType", "ALL",
                "LogDestinationType", "s3", "LogDestination", "arn:aws:s3:::" + bucket).statusCode(200)
                .extract().xmlPath().getString("CreateFlowLogsResponse.flowLogIdSet.item");
        cleanup.register(() -> query(port, EC2, "DeleteFlowLogs", "FlowLogId.1", flowLog).statusCode(200));
        int atCreation = files(port, s3, bucket);

        Thread generator = new Thread(flowLogs::generateForAll);
        generator.start();
        generator.join();

        assertTrue(files(port, s3, bucket) > atCreation, "only the file of the creation was delivered");
    }

    private static int files(int port, String s3, String bucket) {
        return given().port(port).header("Authorization", s3).get("/" + bucket).then().statusCode(200)
                .extract().xmlPath().getInt("ListBucketResult.Contents.size()");
    }
}
