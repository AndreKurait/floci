package io.floci.aws.testing;

import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;

import static io.restassured.RestAssured.given;

/**
 * Service Catalog JSON calls signed for an account and a Region, over the test's RestAssured port. The caller
 * registers the AWS JSON content types first ({@link RestAssuredJsonUtils#configureAwsContentTypes}).
 */
public final class ServiceCatalogRequests {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/servicecatalog/aws4_request";

    private ServiceCatalogRequests() {}

    /** {@code AWS242ServiceCatalogService.<action>} with {@code body}, for the default account in us-east-1. */
    public static Response call(String action, String body) {
        return given()
                .contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWS242ServiceCatalogService." + action)
                .header("Authorization", AUTH_HEADER)
                .body(body)
            .when()
                .post("/");
    }

    /** Creates a product named {@code name} with one provisioning artifact and returns its id. */
    public static String createProduct(String name) {
        return call("CreateProduct", "{\"Name\":\"" + name + "\",\"Owner\":\"floci-test\","
                + "\"ProductType\":\"CLOUD_FORMATION_TEMPLATE\",\"IdempotencyToken\":\"" + name + "\","
                + "\"ProvisioningArtifactParameters\":[{\"Name\":\"v1\"}]}")
                .then().statusCode(200)
                .extract().path("ProductViewDetail.ProductViewSummary.Id");
    }

    /** {@code AWS242ServiceCatalogService.<action>} with {@code body}, signed for {@code account} in {@code region}. */
    public static ValidatableResponse call(String action, String account, String region, String body) {
        return given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWS242ServiceCatalogService." + action)
                .header("Authorization", EnforcementFixtures.auth(account, "20260918", region, "servicecatalog"))
                .body(body)
        .when().post("/")
        .then();
    }
}
