package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * An error of a Query service names its request in a {@code RequestId} beside {@code Error}, where AWS writes it for
 * each of these services. A success has it in {@code ResponseMetadata}.
 */
@QuarkusTest
class AwsQueryErrorEnvelopeIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "iam, 2010-05-08, GetUser, UserName=envelope-none, NoSuchEntity",
            "sts, 2011-06-15, AssumeRole, RoleSessionName=envelope, ",
            "sns, 2010-03-31, GetTopicAttributes, TopicArn=arn:aws:sns:us-east-1:000000000000:envelope-none, NotFound",
            "sqs, 2012-11-05, GetQueueUrl, QueueName=envelope-none, AWS.SimpleQueueService.NonExistentQueue",
            "cloudformation, 2010-05-15, DescribeStacks, StackName=envelope-none, ValidationError",
            "autoscaling, 2011-01-01, DeleteAutoScalingGroup, AutoScalingGroupName=envelope-none, ValidationError",
            "elasticloadbalancing, 2012-06-01, DescribeLoadBalancers, LoadBalancerNames.member.1=envelope-none, "
                    + "LoadBalancerNotFound",
            "elasticloadbalancing, 2015-12-01, DescribeLoadBalancers, Names.member.1=envelope-none, "
                    + "LoadBalancerNotFound",
            "rds, 2014-10-31, DescribeDBInstances, DBInstanceIdentifier=envelope-none, DBInstanceNotFound",
            "redshift, 2012-12-01, DescribeClusters, ClusterIdentifier=envelope-none, ClusterNotFound",
            "elasticache, 2015-02-02, DescribeCacheClusters, CacheClusterId=envelope-none, CacheClusterNotFound",
            "monitoring, 2010-08-01, SetAlarmState, AlarmName=envelope-none, "
    })
    void theRequestIdStandsBesideTheError(String service, String version, String action, String parameter,
                                          String code) {
        String[] named = parameter.split("=", 2);
        RequestSpecification request = given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/" + service
                        + "/aws4_request")
                .formParam("Action", action)
                .formParam("Version", version)
                .formParam(named[0], named[1]);

        Response response = request.post("/");

        XmlPath body = response.xmlPath();
        if (code != null) {
            assertEquals(code, body.getString("ErrorResponse.Error.Code"), response.asString());
        }
        assertFalse(body.getString("ErrorResponse.Error.Code").isEmpty(), response.asString());
        assertEquals(response.header("x-amzn-RequestId"), body.getString("ErrorResponse.RequestId"));
        assertFalse(response.asString().contains("ResponseMetadata"), response.asString());
    }
}
