package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a failed update of an {@code AWS::Lambda::MicrovmImage} leaves behind: a later resource fails
 * the update after the image took another description, environment, build role and code artifact, and the rollback
 * gives back what the previous template declared. The restore is a rebuild like any update, so the
 * version it mints carries the previous build inputs and the failed update's version stays in the history.
 */
@QuarkusTest
class LambdaMicrovmImageRollbackCfnIntegrationTest {

    private static final String IMAGES = "/2025-09-09/microvm-images";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-microvm-rollback");

    @Inject
    LambdaMicrovmsService microvms;

    // Catches: an image whose update changed its description, build role and code artifact kept all three
    // after the rollback, so the next build ran from the code and role the failed update had chosen.
    @Test
    void aLaterFailureGivesTheImageItsPreviousDescriptionBuildRoleAndCodeArtifact() {
        String name = "cfn-rb-image-" + Long.toString(System.nanoTime(), 36);
        stack.create(template(name, "first", "build-a", "a.zip", ""));

        stack.update(template(name, "second", "build-b", "b.zip", CfnStackWaits.failingResourceAfter("Image")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("first", microvms.getImage("us-east-1", name).description);
        given().get(IMAGES + "/" + name).then().statusCode(200)
                .body("latestActiveImageVersion", equalTo("3.0"));
        given().get(IMAGES + "/" + name + "/versions/3.0").then().statusCode(200)
                .body("buildRoleArn", equalTo("arn:aws:iam::000000000000:role/build-a"))
                .body("codeArtifact.uri", equalTo("s3://cfn-bucket/a.zip"))
                .body("environmentVariables.STAGE", equalTo("first"));
        given().get(IMAGES + "/" + name + "/versions/2.0").then().statusCode(200)
                .body("buildRoleArn", equalTo("arn:aws:iam::000000000000:role/build-b"))
                .body("codeArtifact.uri", equalTo("s3://cfn-bucket/b.zip"))
                .body("environmentVariables.STAGE", equalTo("second"));
    }

    private static String template(String name, String description, String role, String artifact, String failing) {
        return """
                {
                  "Resources": {
                    "Image": {
                      "Type": "AWS::Lambda::MicrovmImage",
                      "Properties": {
                        "Name": "%s",
                        "BaseImageArn": "arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1",
                        "BuildRoleArn": "arn:aws:iam::000000000000:role/%s",
                        "CodeArtifact": {"Uri": "s3://cfn-bucket/%s"},
                        "EnvironmentVariables": [{"Key": "STAGE", "Value": "%s"}],
                        "Description": "%s"
                      }
                    }%s
                  }
                }
                """.formatted(name, role, artifact, description, description, failing);
    }
}
