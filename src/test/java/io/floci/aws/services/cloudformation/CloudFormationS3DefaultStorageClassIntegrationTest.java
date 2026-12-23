package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.CFN_AUTH;
import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.createStack;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::S3::Bucket}'s {@code DefaultStorageClass} reaches the bucket on create and on update, an update that
 * leaves it out keeping what the bucket has, and a failed update puts back what the bucket had.
 */
@QuarkusTest
class CloudFormationS3DefaultStorageClassIntegrationTest {

    @Test
    void aBucketTakesTheDeclaredDefaultStorageClassAndAnUpdateChangesOrDropsIt() {
        String stack = "cfn-dsc-" + Long.toString(System.nanoTime(), 36);

        createStack(stack, template(stack, "\"DefaultStorageClass\": \"INTELLIGENT_TIERING\"", false));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", CFN_AUTH);
        assertEquals("INTELLIGENT_TIERING", defaultClass(stack));

        updateStack(stack, template(stack, "\"Tags\": [{\"Key\": \"k\", \"Value\": \"v\"}]", false));
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals("STANDARD", defaultClass(stack));

        updateStack(stack, template(stack, "\"DefaultStorageClass\": \"INTELLIGENT_TIERING\"", false));
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals("INTELLIGENT_TIERING", defaultClass(stack));

        updateStack(stack, template(stack, "\"DefaultStorageClass\": \"STANDARD\"", false));
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals("STANDARD", defaultClass(stack));

        deleteStack(stack);
    }

    @Test
    void aFailedUpdatePutsTheDefaultStorageClassBack() {
        String stack = "cfn-dsc-back-" + Long.toString(System.nanoTime(), 36);

        createStack(stack, template(stack, "\"DefaultStorageClass\": \"INTELLIGENT_TIERING\"", false));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", CFN_AUTH);

        updateStack(stack, template(stack, "\"DefaultStorageClass\": \"STANDARD\"", true));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        assertEquals("INTELLIGENT_TIERING", defaultClass(stack));

        deleteStack(stack);
    }

    private static String template(String bucket, String properties, boolean failing) {
        String failure = failing ? """
                , "Failure": {
                  "Type": "AWS::SecretsManager::Secret",
                  "DependsOn": "Bucket",
                  "Properties": {
                    "SecretString": "explicit", "GenerateSecretString": {"PasswordLength": 32}
                  }
                }
                """ : "";
        return """
                {"Resources": {
                  "Bucket": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%s", %s}}%s
                }}
                """.formatted(bucket, properties, failure);
    }

    private static String defaultClass(String bucket) {
        return given().queryParam("default-storage-class", "")
                .when().get("/" + bucket)
                .then().statusCode(200)
                .extract().xmlPath().getString("DefaultStorageClassConfiguration.DefaultStorageClass");
    }

    private static void updateStack(String stack, String template) {
        cfn("UpdateStack", stack).formParam("TemplateBody", template).when().post("/").then().statusCode(200);
    }

    private static void deleteStack(String stack) {
        cfn("DeleteStack", stack).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static RequestSpecification cfn(String action, String stack) {
        return given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stack);
    }
}
