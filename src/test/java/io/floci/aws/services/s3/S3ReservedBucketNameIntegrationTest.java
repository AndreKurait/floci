package io.floci.aws.services.s3;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** No bucket is made under a name S3 reserves, with the answers S3 was recorded giving. */
@QuarkusTest
class S3ReservedBucketNameIntegrationTest {

    private static final String STARTS = "The requested bucket name starts with a reserved prefix";

    @Inject
    S3Service s3;

    @ParameterizedTest
    @CsvSource({"sthree-reports, starts with a reserved prefix", "amzn-s3-demo-reports, starts with a reserved prefix",
            "reports-s3alias, ends with a reserved suffix", "reports--ol-s3, ends with a reserved suffix",
            "reports.mrap, ends with a reserved suffix", "reports--table-s3, ends with a reserved suffix"})
    void createBucketRefusesAReservedName(String bucket, String reason) {
        given().when().put("/" + bucket).then().statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", equalTo("The requested bucket name " + reason));
        given().when().head("/" + bucket).then().statusCode(404);
    }

    @Test
    void onlyCreateBucketReadsAnUnknownAccessPointAliasAsABucketName() {
        given().header("Host", "reports-s3alias.localhost").when().put("/").then().statusCode(403)
                .body("Error.Message", equalTo("The requested bucket name ends with a reserved suffix"));
        for (String path : List.of("/reports-s3alias?acl", "/reports-s3alias/a.txt")) {
            given().body("x").when().put(path).then().statusCode(404).body("Error.Code", equalTo("NoSuchAccessPoint"));
        }
    }

    @Test
    void aStackMakesNoBucketUnderAReservedName() {
        String stack = "reserved-bucket-name";
        stackAction("CreateStack", stack, """
                {"Resources": {"Bucket": {"Type": "AWS::S3::Bucket",
                  "Properties": {"BucketName": "amzn-s3-demo-stack"}}}}""");
        assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        stackAction("DescribeStackEvents", stack, null).body(containsString(STARTS));
        given().when().head("/amzn-s3-demo-stack").then().statusCode(404);
        stackAction("DeleteStack", stack, null);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void aBucketThatHasSuchANameAlreadyIsUsedAndDeleted() {
        String bucket = "amzn-s3-demo-existing";
        s3.createBucket(bucket, "us-east-1");

        given().when().put("/" + bucket).then().statusCode(200);
        given().body("kept").when().put("/" + bucket + "/a.txt").then().statusCode(200);
        given().when().get("/" + bucket + "/a.txt").then().statusCode(200).body(equalTo("kept"));
        given().when().delete("/" + bucket + "/a.txt").then().statusCode(204);
        given().when().delete("/" + bucket).then().statusCode(204);
    }

    private static ValidatableResponse stackAction(String action, String stack, String template) {
        RequestSpecification request = given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", action).formParam("StackName", stack);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        return request.when().post("/").then().statusCode(200);
    }
}
