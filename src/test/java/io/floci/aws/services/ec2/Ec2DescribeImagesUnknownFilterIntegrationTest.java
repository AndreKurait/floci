package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeImages refuses a filter name it does not serve, and a name it does serve narrows the answer.
 *
 * <p>The matcher answered true for a name it did not recognise, so a filter on the description, the manifest location
 * or a block device mapping returned every image in the account instead of the ones asked for.
 */
@QuarkusTest
class Ec2DescribeImagesUnknownFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";

    private static ValidatableResponse describeImages(String filterName, String value) {
        return given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "self")
            .formParam("Filter.1.Name", filterName)
            .formParam("Filter.1.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then();
    }

    @Test
    void anUnknownFilterNameIsRefused() {
        describeImages("not-a-filter", "anything")
            .statusCode(400)
            .body(containsString("InvalidParameterValue"))
            .body(containsString("not-a-filter"));
    }

    @Test
    void theDocumentedFilterNamesNarrowRatherThanMatchingEveryImage() {
        String name = "describe-images-filter-" + UUID.randomUUID();
        String description = "filter test " + UUID.randomUUID();
        String imageId = given()
            .formParam("Action", "RegisterImage").formParam("Name", name)
            .formParam("Description", description).formParam("Architecture", "arm64")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .extract().path("RegisterImageResponse.imageId");

        try {
            describeImages("description", description).statusCode(200)
                .body(containsString(imageId));
            describeImages("description", description + "-other").statusCode(200)
                .body(not(containsString(imageId)));
            describeImages("manifest-location", "*/" + name).statusCode(200)
                .body(containsString(imageId));
            describeImages("manifest-location", "*/" + name + "-other").statusCode(200)
                .body(not(containsString(imageId)));
            describeImages("creation-date", "1999-*").statusCode(200)
                .body(not(containsString(imageId)));
            describeImages("block-device-mapping.volume-type", "gp3").statusCode(200)
                .body(not(containsString(imageId)));
            describeImages("kernel-id", "aki-*").statusCode(200)
                .body(not(containsString(imageId)));
        } finally {
            given()
                .formParam("Action", "DeregisterImage").formParam("ImageId", imageId)
                .header("Authorization", AUTH_HEADER)
            .when().post("/").then().statusCode(200);
        }
    }
}
