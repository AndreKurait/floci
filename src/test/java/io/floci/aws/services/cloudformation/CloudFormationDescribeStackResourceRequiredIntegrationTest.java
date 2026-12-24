package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * DescribeStackResource requires StackName and LogicalResourceId (botocore's DescribeStackResourceInput). SDKs check
 * them client side, so only a raw Query call leaves one out; CloudFormation answers it with the model validation error.
 */
@QuarkusTest
class CloudFormationDescribeStackResourceRequiredIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260101/us-east-1/cloudformation/aws4_request";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-describe-resource");

    @Test
    void aMissingLogicalResourceIdIsAValidationError() {
        describeStackResource().formParam("StackName", "no-such-stack")
            .when().post("/")
            .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo("1 validation error detected: Value null at "
                    + "'logicalResourceId' failed to satisfy constraint: Member must not be null"));
    }

    @Test
    void bothMembersMissingAreReportedTogether() {
        describeStackResource()
            .when().post("/")
            .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message", equalTo("2 validation errors detected: Value null at 'stackName' "
                    + "failed to satisfy constraint: Member must not be null; Value null at 'logicalResourceId' "
                    + "failed to satisfy constraint: Member must not be null"));
    }

    /** Also what a client gets that waits for a resource whose turn in the stack has not come. */
    @Test
    void aResourceTheStackDoesNotHaveIsAValidationError() {
        stack.create("""
                {"Resources": {"Topic": {"Type": "AWS::SNS::Topic"}}}
                """);

        describeStackResource().formParam("StackName", stack.name()).formParam("LogicalResourceId", "Queue")
            .when().post("/")
            .then()
            .statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
            .body("ErrorResponse.Error.Message",
                    equalTo("Resource Queue does not exist for stack " + stack.name()));
    }

    private static RequestSpecification describeStackResource() {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackResource");
    }
}
