package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;
import software.amazon.awssdk.services.glue.GlueClient;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;

/**
 * Glue JSON calls signed for an account and a Region, over the test's RestAssured port. The caller
 * registers the AWS JSON content types first ({@link RestAssuredJsonUtils#configureAwsContentTypes}).
 * Reads through a caller's own SDK client need neither.
 */
public final class GlueRequests {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    private GlueRequests() {}

    /** {@code prefix} plus a short random suffix, so tests never collide on a name. */
    public static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** {@code AWSGlue.<action>} with {@code body}, signed for {@code account} in {@code region}. */
    public static ValidatableResponse call(String action, String account, String region, String body) {
        return given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue." + action)
                .header("Authorization", EnforcementFixtures.auth(account, "20260918", region, "glue"))
                .body(body)
        .when().post("/")
        .then();
    }

    /** The tags of {@code resource}, such as {@code job/load}, of {@code account} in us-east-1. */
    public static Map<String, String> tags(GlueClient glue, String account, String resource) {
        String arn = "arn:aws:glue:us-east-1:" + account + ":" + resource;
        return glue.getTags(request -> request.resourceArn(arn)).tags();
    }
}
