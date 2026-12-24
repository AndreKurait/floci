package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A resource whose delete failed stays in the stack for a later delete or update to retry. When
 * somebody has made a new one under the same name in between, the retry leaves it where it is and
 * says so, rather than removing what the stack never made.
 */
@QuarkusTest
class CloudFormationDeleteFailedReplacementIntegrationTest {

    private static final String LEFT_IN_PLACE = " is no longer the one this stack created, so it is left in place";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void retriedStackDeleteLeavesABucketMadeUnderTheNameSince() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-replaced-" + suffix;
        String stack = "replaced-delete-" + suffix;
        String id = createStack(stack, """
                Resources:
                  Bucket:
                    Type: AWS::S3::Bucket
                    Properties:
                      BucketName: %s
                """.formatted(bucket));
        try {
            CfnStackWaits.awaitStatus(id, "CREATE_COMPLETE");
            given().body("first").put("/" + bucket + "/object.txt").then().statusCode(200);
            deleteStack(stack);
            CfnStackWaits.awaitStatus(id, "DELETE_FAILED");
            replaceBucket(bucket);

            deleteStack(stack);

            CfnStackWaits.awaitStatus(id, "DELETE_COMPLETE");
            given().get("/" + bucket + "/object.txt").then().statusCode(200).body(equalTo("second"));
            Map<String, String> skipped = skippedEvent(id, "Bucket");
            assertEquals("AWS::S3::Bucket " + bucket + LEFT_IN_PLACE, skipped.get("ResourceStatusReason"));
        } finally {
            given().delete("/" + bucket + "/object.txt");
            given().header("Host", bucket + ".localhost").delete("/");
        }
    }

    @Test
    void retriedUpdateCleanupLeavesABucketMadeUnderTheNameSince() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String kept = "cfn-replaced-kept-" + suffix;
        String dropped = "cfn-replaced-dropped-" + suffix;
        String stack = "replaced-update-" + suffix;
        String keptOnly = """
                Resources:
                  Kept:
                    Type: AWS::S3::Bucket
                    Properties:
                      BucketName: %s
                """.formatted(kept);
        String withDropped = keptOnly + """
                  Dropped:
                    Type: AWS::S3::Bucket
                    Properties:
                      BucketName: %s
                """.formatted(dropped);
        // A change of its own, as an update that changes nothing is refused.
        String withMarker = keptOnly + """
                  Marker:
                    Type: AWS::SQS::Queue
                """;
        String id = createStack(stack, withDropped);
        try {
            CfnStackWaits.awaitStatus(id, "CREATE_COMPLETE");
            given().body("first").put("/" + dropped + "/object.txt").then().statusCode(200);
            updateStack(stack, keptOnly);
            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(id).status());
            assertEquals("DELETE_FAILED", resourceStatuses(id).get("Dropped"));
            replaceBucket(dropped);

            updateStack(stack, withMarker);

            assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(id).status());
            given().get("/" + dropped + "/object.txt").then().statusCode(200).body(equalTo("second"));
            assertNull(resourceStatuses(id).get("Dropped"));
            Map<String, String> skipped = skippedEvent(id, "Dropped");
            assertEquals("AWS::S3::Bucket " + dropped + LEFT_IN_PLACE, skipped.get("ResourceStatusReason"));
        } finally {
            given().delete("/" + dropped + "/object.txt");
            given().header("Host", dropped + ".localhost").delete("/");
            deleteStack(stack);
            CfnStackWaits.awaitStackDeleted(stack);
        }
    }

    /** Empties and removes the bucket out of band, then makes one under the same name that holds other data. */
    private static void replaceBucket(String bucket) {
        given().delete("/" + bucket + "/object.txt").then().statusCode(204);
        given().header("Host", bucket + ".localhost").delete("/").then().statusCode(204);
        given().put("/" + bucket).then().statusCode(200);
        given().body("second").put("/" + bucket + "/object.txt").then().statusCode(200);
    }

    private static Map<String, String> skippedEvent(String stackId, String logicalId) {
        String events = cfn("DescribeStackEvents", stackId)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().asString();
        return XmlParser.extractGroups(events, "member").stream()
                .filter(member -> logicalId.equals(member.get("LogicalResourceId"))
                        && "DELETE_SKIPPED".equals(member.get("ResourceStatus")))
                .findFirst().orElseThrow();
    }

    private static Map<String, String> resourceStatuses(String stackId) {
        String xml = cfn("DescribeStackResources", stackId)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().asString();
        return XmlParser.extractPairs(xml, "member", "LogicalResourceId", "ResourceStatus");
    }

    private static String createStack(String stackName, String template) {
        String xml = cfn("CreateStack", stackName)
                .formParam("TemplateBody", template)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().asString();
        int start = xml.indexOf("<StackId>") + "<StackId>".length();
        return xml.substring(start, xml.indexOf("</StackId>", start));
    }

    private static void updateStack(String stackName, String template) {
        cfn("UpdateStack", stackName)
                .formParam("TemplateBody", template)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    private static void deleteStack(String stackName) {
        cfn("DeleteStack", stackName)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }
}
